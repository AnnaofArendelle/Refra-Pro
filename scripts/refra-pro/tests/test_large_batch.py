"""Tripwires for the actual Android entry points, independent of synthetic pager tests."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[3]
APP = ROOT / 'pro/app/src/main/java/dev/refrapro/app'


class BoundedWork(unittest.TestCase):
    def test_worker_cannot_reintroduce_whole_batch_progress_scans(self):
        worker = (APP / 'CompressionService.kt').read_text()
        pager = (APP / 'BatchPager.kt').read_text()
        self.assertNotRegex(worker, r'\bbatchItems\s*\(')
        self.assertEqual(worker.count('db.batchCounts('), 1)
        self.assertIn('counts = { db.batchCounts(batch.id) }', worker)
        self.assertEqual(worker.count('db.batchPage('), 1)
        loop = pager.split('while (visited < total)', 1)[1].split('val final =', 1)[0]
        self.assertNotIn('counts()', loop)
        self.assertEqual(pager.count('counts()'), 2)
        self.assertNotRegex((APP / 'OverwriteEngine.kt').read_text(), r'\.(listFiles|walkTopDown)\(|journals\(context\)')

    def test_no_root_gallery_scan_or_ui_full_history(self):
        self.assertNotIn('queryAll(', (APP / 'ProRuntime.kt').read_text())
        self.assertNotIn('uploadableIds', (ROOT / 'pro/api/src/androidMain/kotlin/dev/refrapro/api/ProRoot.kt').read_text())
        self.assertNotRegex((APP / 'OverwriteUi.kt').read_text(), r'\b(media|entries)\.forEach\s*\{')
        self.assertNotIn('history.forEach', (APP / 'ProActivity.kt').read_text())

    def test_maintenance_cannot_remove_public_media(self):
        worker = (APP / 'ProMaintenanceWorker.kt').read_text()
        self.assertIn('enqueueUniquePeriodicWork', worker)
        self.assertIn('OverwriteEngine.maintain(', worker)
        self.assertNotRegex(worker, r'\.(delete|update|insert|openOutputStream|applyBatch)\s*\(|FreeUpSpaceEngine')
        self.assertNotRegex((APP / 'OverwriteTransaction.kt').read_text().split('fun maintain(', 1)[1].split('fun restore(', 1)[0], r'target\.write\(')

    def test_duplicate_check_still_precedes_queue_and_remote_hit_precedes_put(self):
        worker = (ROOT / 'app/commonApp/src/androidMain/kotlin/com/dot/gallery/cloud/sync/CloudUploadWorker.kt').read_text()
        body = re.sub(r'\s+', '', worker)
        self.assertLess(body.index('isBackupRevisionCached('), body.index('valgatedCandidates='))
        self.assertLess(body.index('task.provider.verifyRemoteContent('), body.index('task.provider.uploadAsset('))
        self.assertIn('if(verified){', body)
        self.assertIn('returnUploadOutcome(alreadyPresent=true)', body)
