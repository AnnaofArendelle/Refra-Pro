/*
 * SPDX-FileCopyrightText: 2027 Refra Pro contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.refrapro.app

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

data class ProArtifact(
    val mediaId: Long,
    val uri: String,
    val sha256: String,
    val size: Long,
    val mtime: Long,
    val mime: String,
    val displayName: String,
    val createdAt: Long,
)

data class ProBatchItem(
    val batchId: String,
    val uri: String,
    val displayName: String,
    val mime: String,
    val mediaId: Long,
    val originalSize: Long,
    val status: String,
    val outputUri: String?,
    val reason: String?,
    val dateTaken: Long? = null,
    val expectedMtime: Long? = null,
    val expectedSha256: String? = null,
)

data class ProBatch(
    val id: String,
    val createdAt: Long,
    val mode: String,
    val status: String,
    val total: Int,
)

data class ProHistoryEntry(
    val id: Long,
    val batchId: String,
    val displayName: String,
    val sourceUri: String,
    val outputUri: String?,
    val status: String,
    val reason: String?,
    val originalSize: Long,
    val outputSize: Long?,
    val createdAt: Long,
)

data class ProDenial(
    val id: Long,
    val configId: Long,
    val mediaId: Long,
    val stage: String,
    val reason: String,
    val createdAt: Long,
)

class ProDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    "refra_pro.db",
    null,
    3,
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE artifacts (
                media_id INTEGER PRIMARY KEY,
                uri TEXT NOT NULL,
                sha256 TEXT NOT NULL,
                size INTEGER NOT NULL,
                mtime INTEGER NOT NULL,
                mime TEXT NOT NULL,
                display_name TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE batches (
                id TEXT PRIMARY KEY,
                created_at INTEGER NOT NULL,
                mode TEXT NOT NULL,
                status TEXT NOT NULL,
                total INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE batch_items (
                batch_id TEXT NOT NULL,
                uri TEXT NOT NULL,
                display_name TEXT NOT NULL,
                mime TEXT NOT NULL,
                media_id INTEGER NOT NULL DEFAULT 0,
                original_size INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL,
                output_uri TEXT,
                reason TEXT,
                PRIMARY KEY (batch_id, uri)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                batch_id TEXT NOT NULL,
                display_name TEXT NOT NULL,
                source_uri TEXT NOT NULL,
                output_uri TEXT,
                status TEXT NOT NULL,
                reason TEXT,
                original_size INTEGER NOT NULL,
                output_size INTEGER,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE denials (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                config_id INTEGER NOT NULL,
                media_id INTEGER NOT NULL,
                stage TEXT NOT NULL,
                reason TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_history_created ON history(created_at DESC)")
        db.execSQL("CREATE INDEX idx_denials_created ON denials(created_at DESC)")
        addKeepJournal(db)
        addOverwriteConsent(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) addKeepJournal(db)
        if (oldVersion < 3) addOverwriteConsent(db)
    }

    private fun addOverwriteConsent(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE batch_items ADD COLUMN expected_mtime INTEGER")
        db.execSQL("ALTER TABLE batch_items ADD COLUMN expected_sha256 TEXT")
    }

    private fun addKeepJournal(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE batches ADD COLUMN settings_json TEXT")
        db.execSQL("ALTER TABLE batch_items ADD COLUMN date_taken INTEGER")
        db.execSQL("""CREATE TABLE publications (
            batch_id TEXT NOT NULL, source_uri TEXT NOT NULL, name TEXT NOT NULL UNIQUE,
            mime TEXT NOT NULL, bytes INTEGER NOT NULL, hash TEXT NOT NULL,
            date_taken INTEGER, source_hash TEXT NOT NULL, destination TEXT UNIQUE,
            PRIMARY KEY(batch_id, source_uri))""")
    }

    internal fun unfinished(): List<String> = readableDatabase.rawQuery(
        "SELECT id FROM batches WHERE mode='KEEP' AND status IN ('QUEUED','RUNNING') ORDER BY created_at", null
    ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }

    internal fun batchOptions(id: String): String? = readableDatabase.rawQuery(
        "SELECT settings_json FROM batches WHERE id=?", arrayOf(id)
    ).use { if (it.moveToFirst()) it.getString(0) else null }

    internal fun prepare(item: ProBatchItem, receipt: Publication) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertOrThrow("publications", null, ContentValues().apply {
                put("batch_id", item.batchId)
                put("source_uri", item.uri)
                put("name", receipt.name)
                put("mime", receipt.mime)
                put("bytes", receipt.size)
                put("hash", receipt.hash)
                put("date_taken", receipt.dateTaken)
                put("source_hash", receipt.sourceHash)
            })
            updateItem(item.batchId, item.uri, "SAVING")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    internal fun receipt(item: ProBatchItem): Publication? = readableDatabase.rawQuery(
        "SELECT name,mime,bytes,hash,date_taken,source_hash,destination FROM publications WHERE batch_id=? AND source_uri=?",
        arrayOf(item.batchId, item.uri)
    ).use { c ->
        if (c.moveToFirst()) Publication(c.getString(0), c.getString(1), c.getLong(2), c.getString(3),
            c.getLongOrNull("date_taken"), c.getString(5), c.getStringOrNull("destination")) else null
    }

    internal fun bindDestination(item: ProBatchItem, destination: String) {
        check(writableDatabase.update("publications", ContentValues().apply { put("destination", destination) },
            "batch_id=? AND source_uri=? AND destination IS NULL", arrayOf(item.batchId, item.uri)) == 1)
    }

    fun isPublishing(uri: String): Boolean = readableDatabase.rawQuery(
        """SELECT 1 FROM publications p JOIN batch_items i ON i.batch_id=p.batch_id AND i.uri=p.source_uri
           WHERE p.destination=? AND i.status!='COMPRESSED' LIMIT 1""", arrayOf(uri)
    ).use { it.moveToFirst() }

    /** One transaction for history, artifact and terminal state; redelivery cannot issue a second receipt. */
    internal fun finish(item: ProBatchItem, status: String, reason: String?, artifact: ProArtifact? = null) {
        require(status in KeepPolicy.terminal && (status == "COMPRESSED") == (artifact != null))
        val db = writableDatabase
        db.beginTransaction()
        try {
            val changed = db.update("batch_items", ContentValues().apply {
                put("status", status)
                put("reason", reason)
                put("output_uri", artifact?.uri)
            }, "batch_id=? AND uri=? AND status IN ('QUEUED','PROCESSING','SAVING')", arrayOf(item.batchId, item.uri))
            check(changed == 1)
            if (artifact != null) upsertArtifact(artifact)
            insertHistory(ProHistoryEntry(0, item.batchId, item.displayName, item.uri, artifact?.uri,
                status, reason, item.originalSize, artifact?.size, System.currentTimeMillis()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun artifact(mediaId: Long): ProArtifact? = readableDatabase.query(
        "artifacts", null, "media_id = ?", arrayOf(mediaId.toString()), null, null, null
    ).use { c -> if (c.moveToFirst()) c.toArtifact() else null }

    fun artifacts(): List<ProArtifact> = readableDatabase.query(
        "artifacts", null, null, null, null, null, "created_at DESC"
    ).use { c ->
        buildList { while (c.moveToNext()) add(c.toArtifact()) }
    }

    fun upsertArtifact(value: ProArtifact) {
        val cv = ContentValues().apply {
            put("media_id", value.mediaId)
            put("uri", value.uri)
            put("sha256", value.sha256)
            put("size", value.size)
            put("mtime", value.mtime)
            put("mime", value.mime)
            put("display_name", value.displayName)
            put("created_at", value.createdAt)
        }
        check(writableDatabase.insertWithOnConflict("artifacts", null, cv, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
    }

    fun removeArtifact(mediaId: Long) {
        writableDatabase.delete("artifacts", "media_id = ?", arrayOf(mediaId.toString()))
    }

    fun createBatch(items: List<ProBatchItem>, mode: String): String {
        require(items.isNotEmpty() && mode in setOf("KEEP", "OVERWRITE"))
        val current = ProRuntime.settingsStore.load()
        if (mode == "OVERWRITE") require(current.anyCompressionEntry && current.overwriteEnabled &&
            items.all { it.mediaId > 0 && it.expectedMtime != null && it.expectedSha256?.length == 64 })
        val settings = CompressionService.snapshot(current)
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        writableDatabase.beginTransaction()
        try {
            writableDatabase.insertOrThrow("batches", null, ContentValues().apply {
                put("id", id)
                put("created_at", now)
                put("mode", mode)
                put("settings_json", settings)
                put("status", "QUEUED")
                put("total", items.size)
            })
            items.forEach { item ->
                writableDatabase.insertOrThrow("batch_items", null, ContentValues().apply {
                    put("batch_id", id)
                    put("uri", item.uri)
                    put("display_name", item.displayName)
                    put("mime", item.mime)
                    put("media_id", item.mediaId)
                    put("original_size", item.originalSize)
                    put("date_taken", item.dateTaken)
                    put("expected_mtime", item.expectedMtime)
                    put("expected_sha256", item.expectedSha256)
                    put("status", "QUEUED")
                })
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
        return id
    }

    fun batch(id: String): ProBatch? = readableDatabase.query(
        "batches", null, "id = ?", arrayOf(id), null, null, null
    ).use { c ->
        if (!c.moveToFirst()) null else ProBatch(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
            mode = c.getString(c.getColumnIndexOrThrow("mode")),
            status = c.getString(c.getColumnIndexOrThrow("status")),
            total = c.getInt(c.getColumnIndexOrThrow("total")),
        )
    }

    fun batchItems(batchId: String): List<ProBatchItem> = readableDatabase.query(
        "batch_items", null, "batch_id = ?", arrayOf(batchId), null, null, "uri"
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(
                    ProBatchItem(
                        batchId = batchId,
                        uri = c.getString(c.getColumnIndexOrThrow("uri")),
                        displayName = c.getString(c.getColumnIndexOrThrow("display_name")),
                        mime = c.getString(c.getColumnIndexOrThrow("mime")),
                        mediaId = c.getLong(c.getColumnIndexOrThrow("media_id")),
                        originalSize = c.getLong(c.getColumnIndexOrThrow("original_size")),
                        status = c.getString(c.getColumnIndexOrThrow("status")),
                        outputUri = c.getStringOrNull("output_uri"),
                        reason = c.getStringOrNull("reason"),
                        dateTaken = c.getLongOrNull("date_taken"),
                        expectedMtime = c.getLongOrNull("expected_mtime"),
                        expectedSha256 = c.getStringOrNull("expected_sha256"),
                    )
                )
            }
        }
    }

    fun updateItem(batchId: String, uri: String, status: String, outputUri: String? = null, reason: String? = null) {
        writableDatabase.update(
            "batch_items",
            ContentValues().apply {
                put("status", status)
                if (outputUri != null) put("output_uri", outputUri)
                if (reason != null) put("reason", reason)
            },
            "batch_id = ? AND uri = ?",
            arrayOf(batchId, uri),
        )
    }

    fun updateBatchStatus(id: String, status: String) {
        writableDatabase.update("batches", ContentValues().apply { put("status", status) }, "id = ?", arrayOf(id))
    }

    fun insertHistory(entry: ProHistoryEntry) {
        writableDatabase.insertOrThrow("history", null, ContentValues().apply {
            put("batch_id", entry.batchId)
            put("display_name", entry.displayName)
            put("source_uri", entry.sourceUri)
            put("output_uri", entry.outputUri)
            put("status", entry.status)
            put("reason", entry.reason)
            put("original_size", entry.originalSize)
            put("output_size", entry.outputSize)
            put("created_at", entry.createdAt)
        })
    }

    fun history(limit: Int = 100): List<ProHistoryEntry> = readableDatabase.query(
        "history", null, null, null, null, null, "created_at DESC", limit.toString()
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(
                    ProHistoryEntry(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        batchId = c.getString(c.getColumnIndexOrThrow("batch_id")),
                        displayName = c.getString(c.getColumnIndexOrThrow("display_name")),
                        sourceUri = c.getString(c.getColumnIndexOrThrow("source_uri")),
                        outputUri = c.getStringOrNull("output_uri"),
                        status = c.getString(c.getColumnIndexOrThrow("status")),
                        reason = c.getStringOrNull("reason"),
                        originalSize = c.getLong(c.getColumnIndexOrThrow("original_size")),
                        outputSize = c.getLongOrNull("output_size"),
                        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
                    )
                )
            }
        }
    }

    fun recordDenial(configId: Long, mediaId: Long, stage: String, reason: String) {
        val db = writableDatabase
        db.delete(
            "denials",
            "config_id = ? AND media_id = ? AND stage = ? AND reason = ?",
            arrayOf(configId.toString(), mediaId.toString(), stage, reason),
        )
        db.insert("denials", null, ContentValues().apply {
            put("config_id", configId)
            put("media_id", mediaId)
            put("stage", stage)
            put("reason", reason)
            put("created_at", System.currentTimeMillis())
        })
    }

    fun denials(limit: Int = 200): List<ProDenial> = readableDatabase.query(
        "denials", null, null, null, null, null, "created_at DESC", limit.toString()
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(
                    ProDenial(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        configId = c.getLong(c.getColumnIndexOrThrow("config_id")),
                        mediaId = c.getLong(c.getColumnIndexOrThrow("media_id")),
                        stage = c.getString(c.getColumnIndexOrThrow("stage")),
                        reason = c.getString(c.getColumnIndexOrThrow("reason")),
                        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
                    )
                )
            }
        }
    }

    fun clearDenials(configId: Long? = null) {
        if (configId == null) writableDatabase.delete("denials", null, null)
        else writableDatabase.delete("denials", "config_id = ?", arrayOf(configId.toString()))
    }

    private fun Cursor.toArtifact() = ProArtifact(
        mediaId = getLong(getColumnIndexOrThrow("media_id")),
        uri = getString(getColumnIndexOrThrow("uri")),
        sha256 = getString(getColumnIndexOrThrow("sha256")),
        size = getLong(getColumnIndexOrThrow("size")),
        mtime = getLong(getColumnIndexOrThrow("mtime")),
        mime = getString(getColumnIndexOrThrow("mime")),
        displayName = getString(getColumnIndexOrThrow("display_name")),
        createdAt = getLong(getColumnIndexOrThrow("created_at")),
    )

    private fun Cursor.getStringOrNull(column: String): String? {
        val index = getColumnIndex(column)
        return if (index >= 0 && !isNull(index)) getString(index) else null
    }

    private fun Cursor.getLongOrNull(column: String): Long? {
        val index = getColumnIndex(column)
        return if (index >= 0 && !isNull(index)) getLong(index) else null
    }
}
