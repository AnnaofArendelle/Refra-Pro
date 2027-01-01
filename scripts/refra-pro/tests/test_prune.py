# SPDX-License-Identifier: Apache-2.0
"""Run offline with python3 -B scripts/refra-pro/tests/test_prune.py."""
import re
import sqlite3
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3] / 'pro/app/src/main/java/dev/refrapro/app'
DB = (ROOT / 'ProDatabase.kt').read_text()
SQL = dict(re.findall(r'const val (\w+) = """(.*?)"""', (ROOT / 'RetentionSql.kt').read_text(), re.S))
PUBLISHING = re.search(r'fun isPublishing.*?"""(.*?)"""', DB, re.S)[1]
DAY = 86_400_000
NOW = 100 * DAY


def execute(db, name, args):
    return db.execute(SQL[name], {str(i): value for i, value in enumerate(args, 1)})


def database(version=4):
    db = sqlite3.connect(':memory:')
    # Reconstruct v3 from the Android helper, including the pre-existing primary and unique keys.
    for sql in re.findall(r'"""\s*(CREATE TABLE .*?)"""', DB, re.S):
        db.execute(sql)
    for sql in re.findall(r'db.execSQL\("((?:ALTER TABLE|CREATE INDEX) [^"]+)"\)', DB):
        db.execute(sql)
    if version == 4:
        db.executescript(SQL['MIGRATE'].replace('?1', str(NOW - 30 * DAY)))
    return db


def prune(db, now):
    cursor = (-1, '')
    while True:
        rows = execute(db, 'EXPIRED', (*cursor, now - 30 * DAY)).fetchall()
        if not rows:
            break
        for batch, completed, _ in rows:
            cursor = (completed, batch)
            with db:
                execute(db, 'SUMMARIZE', (batch,))
            while True:
                with db:
                    if execute(db, 'DELETE_HISTORY', (batch,)).rowcount < 100:
                        break
            lower = ''
            while True:
                keys = execute(db, 'URI_RANGE', (batch, lower)).fetchall()
                if not keys:
                    break
                args = (batch, lower, keys[min(len(keys), 100) - 1][0])
                with db:
                    execute(db, 'DELETE_PUBLICATIONS', args)
                    execute(db, 'DELETE_ITEMS', args)
                if len(keys) <= 100:
                    break
                lower = keys[100][0]
            execute(db, 'DELETE_BATCH', (batch,))
    for account in db.execute('SELECT DISTINCT config_id FROM denials').fetchall():
        while execute(db, 'TRIM_DENIALS', account).rowcount == 100:
            pass
    db.commit()


def test_pruning_preserves_publishing_guard():
    db = database(3)
    destination = 'content://media/external/images/media/42'
    db.execute("INSERT INTO artifacts VALUES(42,?,'sha',512,1700000000,'image/jpeg','ok',1)", (destination,))
    artifact = 'SELECT media_id,uri,size,mtime FROM artifacts WHERE media_id=42'
    before = db.execute(artifact).fetchone()
    print('BEFORE', *before, sep='\t')
    for batch, status, age, size in [('old', 'DONE', 30, 305), ('new', 'DONE', 29, 1),
                                     ('active', 'RUNNING', 50, 1), ('unsafe', 'DONE', 50, 1)]:
        db.execute("INSERT INTO batches VALUES(?,1,'KEEP',?,?,NULL)", (batch, status, size))
        for i in range(size):
            uri = f'{batch}/{i:03d}'
            state = 'SAVING' if batch in ('unsafe', 'active') else 'FAILED' if i in (0, 101, 304) else 'COMPRESSED'
            dest = None if i == 101 else destination if i == 1 else 'out/' + uri
            db.execute("INSERT INTO batch_items(batch_id,uri,display_name,mime,original_size,status) "
                       "VALUES(?,?,'file','image/jpeg',1024,?)", (batch, uri, state))
            db.execute("INSERT INTO publications VALUES(?,?,?,'image/jpeg',512,'sha',NULL,'src',?)",
                       (batch, uri, uri, dest))
            db.execute("INSERT INTO history VALUES(NULL,?,'file',?,?,?,NULL,1024,?,?)",
                       (batch, uri, dest, state, 512 if state == 'COMPRESSED' else None, NOW - age * DAY))
    db.executescript(SQL['MIGRATE'].replace('?1', str(NOW - 30 * DAY)))
    assert db.execute("SELECT completed_at FROM batches WHERE id='old'").fetchone() == (NOW - 30 * DAY,)
    assert not execute(db, 'EXPIRED', (-1, '', NOW - 30 * DAY - 1)).fetchall()
    db.execute("UPDATE batches SET completed_at=? WHERE id='new'", (NOW - 29 * DAY,))
    for account in (1, 2):
        db.executemany("INSERT INTO denials VALUES(NULL,?,?,'stage','reason',42)",
                       [(account, i) for i in range(450)])

    def guard():
        for key in ('old/000', 'old/304', 'active/000', 'unsafe/000'):
            assert db.execute(PUBLISHING, ('out/' + key,)).fetchone() == (1,)
        assert db.execute(PUBLISHING, (destination,)).fetchone() is None

    guard()
    # Simulate death in the middle of history GC; retries must not recalculate reduced totals.
    execute(db, 'SUMMARIZE', ('old',))
    assert execute(db, 'DELETE_HISTORY', ('old',)).rowcount == 100
    db.commit()
    for _ in range(2):
        prune(db, NOW)
        guard()
        rows = db.execute("SELECT status,original_size,output_size,status_counts FROM history WHERE batch_id='old'").fetchall()
        assert len(rows) == 1 and rows[0][:3] == ('SUMMARY', 305 * 1024, 302 * 512)
        assert set(rows[0][3].split(',')) == {'COMPRESSED:302', 'FAILED:3'}
        for table in ('batch_items', 'publications'):
            assert db.execute(f"SELECT COUNT(*) FROM {table} WHERE batch_id='old'").fetchone() == (2,)
        assert db.execute('SELECT id FROM batches ORDER BY id').fetchall() == [('active',), ('new',), ('unsafe',)]
        assert db.execute('SELECT config_id,COUNT(*),MIN(media_id) FROM denials GROUP BY config_id').fetchall() == [
            (1, 200, 250), (2, 200, 250)]
    after = db.execute(artifact).fetchone()
    assert before == after
    print('ARTIFACT', *after, sep='\t')
    print('PRUNE_GUARD_OK')


import unittest


class PruneRegression(unittest.TestCase):
    def test_pruning_preserves_publishing_guard(self):
        self.assertTrue(__debug__, 'Pruning assertions cannot be disabled')
        test_pruning_preserves_publishing_guard()


if __name__ == '__main__':
    unittest.main()
