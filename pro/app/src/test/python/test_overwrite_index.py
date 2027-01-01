# SPDX-License-Identifier: Apache-2.0
"""Run via python3 -m unittest discover -s pro/app/src/test/python (no Android SDK)."""
from pathlib import Path
import re
import sqlite3
import unittest


SOURCE = (Path(__file__).resolve().parents[2] / 'main/java/dev/refrapro/app/OverwriteIndex.kt').read_text()
# Run the literal statements used by production, including their actual composite indexes.
SQL = re.findall(r'"([^"\n]+)"', SOURCE)


def stmt(prefix):
    matches = {s for s in SQL if s.startswith(prefix)}
    assert len(matches) == 1, matches
    return matches.pop()


class OverwriteIndexTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        for sql in SQL:
            if sql.startswith('CREATE '):
                self.db.execute(sql)
        self.n = 10000
        self.db.executemany(stmt('INSERT OR REPLACE INTO receipts VALUES'), (
            (str(i), 'batch', f'uri/{i}', str(i), 'name', i // 300, 'COMMITTED', 0, 1, i // 200 + 1)
            for i in range(self.n)))

    def test_large_batch_counts_sqlite_steps_not_wall_time(self):
        pair = stmt('SELECT id FROM receipts WHERE uri=')
        target = stmt('SELECT 1 FROM receipts WHERE uri=')
        unknown = stmt('SELECT 1 FROM receipts WHERE pending<')
        batch = stmt('SELECT 1 FROM receipts WHERE batch=')
        steps = 0

        def count():
            nonlocal steps
            steps += 1000
            return int(steps > self.n * 200)  # abort quickly on a quadratic regression

        self.db.set_progress_handler(count, 1000)
        for i in range(self.n):
            uri = f'uri/{i}'
            self.assertIsNone(self.db.execute(unknown).fetchone())
            self.assertIsNone(self.db.execute(target, (uri, '')).fetchone())
            self.assertIsNone(self.db.execute(batch, ('batch',)).fetchone())
            self.assertEqual(self.db.execute(pair, (uri, 'batch')).fetchall(), [(str(i),)])
        self.assertLess(steps, self.n * 200)

    def test_recovery_and_fail_closed_guards(self):
        self.db.execute("UPDATE receipts SET pending=1,state='WRITING' WHERE id='4'")
        self.assertEqual(self.db.execute(stmt('SELECT id FROM receipts WHERE pending=1'), ('',)).fetchall(), [('4',)])
        self.assertTrue(self.db.execute(stmt('SELECT 1 FROM receipts WHERE media='), ('4', '')).fetchone())
        self.assertTrue(self.db.execute(stmt('SELECT 1 FROM receipts WHERE batch='), ('batch',)).fetchone())
        exact = stmt('SELECT 1 FROM receipts WHERE uri=')
        self.assertTrue(self.db.execute(exact, ('uri/4', 'previous')).fetchone())
        self.assertIsNone(self.db.execute(exact, ('uri/4', '4')).fetchone())
        unknown = stmt('SELECT 1 FROM receipts WHERE pending<')
        self.db.execute(stmt('INSERT OR REPLACE INTO receipts(id,created,pending) VALUES(?,0,-2)'), ('5',))
        self.assertTrue(self.db.execute(unknown).fetchone())
        self.db.execute(stmt('INSERT OR REPLACE INTO receipts(id,created,pending) VALUES(?,?,-1)'), ('5', 42))
        self.assertTrue(self.db.execute(unknown).fetchone())

    def test_tied_pages_use_seeks_and_do_not_skip_after_expiry(self):
        select = stmt('SELECT id,batch,uri,name,created,state,exportable,due')
        for key, first, more, args, expected in [
                (4, ' ORDER BY created', ' WHERE (created,id)', ('100',), self.n),
                (7, ' WHERE due<=', ' WHERE due IS', ('20', '100'), 4000)]:
            page = self.db.execute(select + stmt(first), args).fetchall()
            seen = []
            while page:
                seen.extend((r[key], r[0]) for r in page)
                if key == 7:
                    self.db.executemany('UPDATE receipts SET due=NULL WHERE id=?', ((r[0],) for r in page))
                args = (str(page[-1][key]), page[-1][0], '100')
                query = select + stmt(more)
                plan = self.db.execute('EXPLAIN QUERY PLAN ' + query, args).fetchall()
                self.assertIn('SEARCH', str(plan))
                self.assertNotIn('TEMP B-TREE', str(plan))
                page = self.db.execute(query, args).fetchall()
            self.assertEqual(len(seen), expected)
            self.assertEqual(seen, sorted(set(seen), reverse=True))
