"""No network or repository writes: all release operations use a fake GitHub API."""
import hashlib
import io
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import publish_latest as pub

REPO = 'owner/Refra-Pro'
ROOT = 'repos/' + REPO
TAG = '6.0.2-pro.1'
SHA = 'a' * 40
OTHER = 'b' * 40
ENDPOINT = ROOT + '/releases/123'


class GitHub:
    def __init__(self):
        self.head = SHA
        self.branch = 'refra-pro'
        self.tag = None
        self.release = None
        self.assets = []
        self.writes = []
        self.latest = None

    def api(self, endpoint, method='GET', payload=None):
        if method == 'POST' and endpoint == ROOT + '/releases':
            assert self.release is None and payload['target_commitish'] == SHA and payload['draft'] is True
            self.release = dict(payload, id=123)
            self.writes.append('draft')
            return self.release.copy()
        if method == 'PATCH' and endpoint == ENDPOINT:
            assert self.release['draft'] is True and payload == {'draft': False, 'make_latest': 'true'}
            assert self.head == SHA and len(self.assets) == 3
            self.writes.append('publish')
            self.tag = SHA
            self.release['draft'] = False
            self.latest = self.release
            return self.release.copy()
        assert method == 'GET' and payload is None
        if endpoint == ROOT:
            return {'default_branch': self.branch}
        if endpoint == ROOT + '/branches/refra-pro':
            return {'commit': {'sha': self.head}}
        if endpoint == ROOT + '/git/matching-refs/tags/' + TAG:
            return [{'ref': 'refs/tags/' + TAG, 'object': {'type': 'commit', 'sha': self.tag}}] if self.tag else []
        if endpoint == ROOT + '/releases?per_page=100&page=1':
            return [self.release.copy()] if self.release else []
        if endpoint == ENDPOINT:
            return self.release.copy()
        if endpoint == ENDPOINT + '/assets?per_page=100':
            return self.assets.copy()
        if endpoint == ROOT + '/releases/latest':
            return self.latest.copy()
        raise AssertionError(endpoint)

    def upload(self, repo, release_id, path):
        assert repo == REPO and release_id == 123 and self.release['draft'] is True
        assert path.name not in (row['name'] for row in self.assets)
        self.writes.append(path.name)
        self.assets.append({'name': path.name, 'state': 'uploaded', 'size': path.stat().st_size,
                            'digest': 'sha256:' + hashlib.sha256(path.read_bytes()).hexdigest()})


class ManualLatest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        with zipfile.ZipFile(self.folder / pub.APK, 'w') as apk:
            apk.writestr('AndroidManifest.xml', 'fixture')
            apk.writestr('classes.dex', b'fixture')
        (self.folder / pub.NOTES).write_text('Release notes\n', encoding='utf-8')
        self.sums = self.folder / pub.SUMS
        self.sums.write_text(''.join(hashlib.sha256((self.folder / name).read_bytes()).hexdigest() + '  ' + name + '\n'
                                     for name in [pub.APK, pub.NOTES]))
        self.gh = GitHub()
        verify = patch.object(pub, 'verify_download')
        self.verify = verify.start()
        self.addCleanup(verify.stop)
        for name in ['api', 'upload']:
            mock = patch.object(pub, name, side_effect=getattr(self.gh, name))
            setattr(self, name, mock.start())
            self.addCleanup(mock.stop)

    def publish(self, dry_run=False):
        return pub.publish(REPO, TAG, SHA, self.folder, dry_run)

    def interrupted(self):
        def upload(repo, rid, path):
            if path.name == pub.SUMS:
                raise ValueError('interrupted')
            self.gh.upload(repo, rid, path)
        self.upload.side_effect = upload
        with self.assertRaisesRegex(ValueError, 'interrupted'):
            self.publish()
        self.assertTrue(self.gh.release['draft'])
        self.assertIsNone(self.gh.tag)
        self.assertEqual(['draft', pub.APK], self.gh.writes)
        self.gh.writes.clear()
        self.upload.side_effect = self.gh.upload

    def test_publish_latest_then_retry_never_rewrites_published_release(self):
        self.assertEqual('PUBLISHED_LATEST', self.publish()['status'])
        self.assertEqual(['draft', *pub.FILES, 'publish'], self.gh.writes)
        self.gh.writes.clear()
        self.gh.latest = {'id': 999}
        self.assertEqual('ALREADY_PUBLISHED', self.publish()['status'])
        self.assertEqual([], self.gh.writes)

    def test_download_mismatch_fails_without_rewriting(self):
        self.verify.side_effect = ValueError('Public APK differs')
        with self.assertRaisesRegex(ValueError, 'Public APK differs'):
            self.publish()
        self.assertEqual(['draft', *pub.FILES, 'publish'], self.gh.writes)
        self.gh.writes.clear()
        self.verify.side_effect = None
        self.assertEqual('ALREADY_PUBLISHED', self.publish()['status'])
        self.assertFalse(self.gh.writes)
        self.assertEqual(self.verify.call_count, 2)

    def test_resume_only_missing_assets_and_dry_run_no_mutations(self):
        self.assertEqual('WOULD_CREATE_DRAFT', self.publish(True)['status'])
        self.assertEqual([], self.gh.writes)
        self.interrupted()
        self.assertEqual([pub.SUMS, pub.NOTES], self.publish(True)['missing'])
        self.assertEqual([], self.gh.writes)
        self.assertEqual('PUBLISHED_LATEST', self.publish()['status'])
        self.assertEqual([pub.SUMS, pub.NOTES, 'publish'], self.gh.writes)

    def test_reject_existing_tag_without_matching_release(self):
        for ref in (OTHER, SHA):
            self.gh.tag = ref
            with self.assertRaises(ValueError):
                self.publish()
        self.assertEqual([], self.gh.writes)

    def test_moved_branch_before_or_during_upload(self):
        self.gh.head = OTHER
        with self.assertRaisesRegex(ValueError, 'branch moved'):
            self.publish()
        self.assertEqual([], self.gh.writes)
        self.gh.head = SHA
        def change(*args):
            self.gh.upload(*args)
            self.gh.head = OTHER
        self.upload.side_effect = change
        with self.assertRaisesRegex(ValueError, 'branch moved'):
            self.publish()
        self.assertIsNone(self.gh.latest)

    def test_corrupt_upload_cannot_publish(self):
        def bad(*args):
            self.gh.upload(*args)
            self.gh.assets[-1]['digest'] = None
        self.upload.side_effect = bad
        with self.assertRaisesRegex(ValueError, 'Unverified remote asset'):
            self.publish()
        self.assertTrue(self.gh.release['draft'])
        self.assertIsNone(self.gh.latest)

    def test_reject_unrelated_draft_and_previous_mismatched_asset(self):
        self.interrupted()
        self.gh.release['target_commitish'] = OTHER
        with self.assertRaisesRegex(ValueError, 'Draft'):
            self.publish()
        self.gh.release['target_commitish'] = SHA
        self.gh.assets[0]['size'] += 1
        with self.assertRaisesRegex(ValueError, 'Unverified'):
            self.publish()
        self.assertEqual([], self.gh.writes)

    def test_reject_incomplete_or_conflicting_published_release(self):
        self.publish()
        self.gh.writes.clear()
        self.gh.assets.pop()
        with self.assertRaisesRegex(ValueError, 'different assets'):
            self.publish()
        self.gh.tag = OTHER
        with self.assertRaisesRegex(ValueError, 'another commit'):
            self.publish()
        self.assertEqual([], self.gh.writes)

    def test_reject_bad_hash_and_untrusted_filenames_without_api_calls(self):
        original = self.sums.read_text()
        for bad in ('0' * 64 + '  ' + pub.APK, original + original, original.replace(pub.APK, '../x.apk')):
            self.sums.write_text(bad)
            with self.assertRaises(ValueError):
                self.publish()
        self.sums.write_text(original)
        self.sums.unlink()
        self.sums.symlink_to(self.folder / pub.NOTES)
        with self.assertRaisesRegex(ValueError, 'unsafe file'):
            self.publish()
        self.api.assert_not_called()

    def test_cli_rejects_injection_and_supports_dry_run(self):
        with patch.dict(os.environ, GITHUB_REPOSITORY=REPO), patch('sys.stdout', new_callable=io.StringIO), \
                patch('sys.stderr', new_callable=io.StringIO):
            for tag, commit, code in [(TAG + ';echo unsafe', SHA, 1), (TAG, '--foo', 1), (TAG, SHA, 0)]:
                with patch.object(sys, 'argv', ['publish_latest.py', '--tag', tag, '--commit=' + commit,
                                               '--assets', str(self.folder), '--dry-run']):
                    self.assertEqual(code, pub.main())
        self.assertEqual([], self.gh.writes)
