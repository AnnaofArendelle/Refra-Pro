// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

/** These statements are also exercised against real SQLite by test_prune.py. */
internal object RetentionSql {
    // v3 has no reliable completion time. Start a full grace period at migration.
    const val MIGRATE = """
        ALTER TABLE batches ADD COLUMN completed_at INTEGER;
        ALTER TABLE history ADD COLUMN status_counts TEXT;
        CREATE INDEX idx_history_batch ON history(batch_id, id);
        CREATE UNIQUE INDEX idx_summary ON history(batch_id) WHERE status='SUMMARY';
        DROP INDEX IF EXISTS idx_history_created;
        CREATE INDEX idx_history_cursor ON history(created_at DESC, id DESC);
        CREATE INDEX idx_batch_counts ON batch_items(batch_id, status);
        CREATE INDEX idx_expiry ON batches(completed_at, id);
        CREATE INDEX idx_denial_account ON denials(config_id, created_at DESC, id DESC);
        UPDATE batches SET completed_at=?1
            WHERE status IN ('DONE','FAILED','CANCELLED');
    """

    const val EXPIRED = """
        SELECT id, completed_at, mode FROM batches
        WHERE (completed_at,id) > (?1,?2) AND completed_at<=?3
          AND status IN ('DONE','FAILED','CANCELLED')
          AND NOT EXISTS (SELECT 1 FROM batch_items WHERE batch_id=batches.id
              AND status NOT IN ('COMPRESSED','NO_GAIN','ALREADY_SMALL','FAILED','CANCELLED'))
        ORDER BY completed_at,id LIMIT 100
    """

    // Insert once before deleting anything. The immutable summary doubles as a restart marker.
    const val SUMMARIZE = """
        INSERT INTO history(batch_id,display_name,source_uri,status,original_size,output_size,created_at,status_counts)
        SELECT id,'','','SUMMARY',
            (SELECT COALESCE(SUM(original_size),0) FROM batch_items WHERE batch_id=?1),
            (SELECT COALESCE(SUM(output_size),0) FROM history WHERE batch_id=?1 AND status='COMPRESSED'),
            completed_at,
            (SELECT GROUP_CONCAT(status || ':' || n) FROM
                (SELECT status,COUNT(*) AS n FROM batch_items WHERE batch_id=?1 GROUP BY status))
        FROM batches WHERE id=?1 AND NOT EXISTS
            (SELECT 1 FROM history WHERE batch_id=?1 AND status='SUMMARY')
    """

    const val DELETE_HISTORY = """
        DELETE FROM history WHERE id IN
            (SELECT id FROM history WHERE batch_id=?1 AND status!='SUMMARY' LIMIT 100)
    """

    // Read one extra key to resume after retained guards without rescanning previous ranges.
    const val URI_RANGE = """
        SELECT uri FROM batch_items WHERE batch_id=?1 AND uri>=?2 ORDER BY uri LIMIT 101
    """

    const val DELETE_PUBLICATIONS = """
        DELETE FROM publications WHERE batch_id=?1 AND source_uri BETWEEN ?2 AND ?3
          AND (destination IS NULL OR EXISTS (SELECT 1 FROM batch_items
              WHERE batch_id=?1 AND uri=publications.source_uri AND status='COMPRESSED'))
    """

    // A non-success with a bound destination must keep BOTH sides of the isPublishing join.
    const val DELETE_ITEMS = """
        DELETE FROM batch_items WHERE batch_id=?1 AND uri BETWEEN ?2 AND ?3
          AND NOT EXISTS (SELECT 1 FROM publications WHERE batch_id=?1 AND source_uri=batch_items.uri)
    """

    const val DELETE_BATCH = """DELETE FROM batches WHERE id=?1"""

    const val TRIM_DENIALS = """
        DELETE FROM denials WHERE id IN (SELECT id FROM denials WHERE config_id=?1
            ORDER BY created_at DESC,id DESC LIMIT 100 OFFSET 200)
    """
}
