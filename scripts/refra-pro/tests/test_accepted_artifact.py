import os
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import accepted_artifact as aa


class AcceptedArtifactTest(unittest.TestCase):
    def setUp(self):
        self.sha = 'a' * 40
        repo = {'full_name': aa.REPO, 'id': 45}
        self.run = dict(id=11, head_repository=repo, repository=repo, event='workflow_dispatch',
                        path=aa.WORKFLOW, head_branch='refra-pro', head_sha=self.sha,
                        status='completed', conclusion='success')
        self.jobs = {'jobs': [dict(name=name, conclusion='success', steps=[dict(name=step, conclusion='success')])
                              for name, step in [('build / build', 'Test and assemble ARM64 NoML Release (unsigned)'),
                                                 ('sign', 'Sign and verify using the Refra Pro release certificate')]]}
        self.artifact = dict(id=22, name=aa.NAME, expired=False, digest='sha256:' + 'b' * 64,
                             workflow_run=dict(id=11, head_branch='refra-pro', head_sha=self.sha,
                                               repository_id=45, head_repository_id=45))

    def identify(self):
        with patch.object(aa, 'api', side_effect=[self.run, self.jobs, self.artifact]):
            return aa.identify(aa.REPO, 'refra-pro', '11', '22', self.sha)

    def test_exact_artifact_only(self):
        self.assertEqual(self.identify(), 'b' * 64)
        for data, key, bad in [(self.run, 'head_sha', 'd' * 40), (self.run, 'path', 'other.yml'),
                               (self.run, 'event', 'pull_request'), (self.run, 'conclusion', 'failure'),
                               (self.jobs['jobs'][1], 'conclusion', 'skipped'), (self.artifact, 'id', 23),
                               (self.artifact, 'expired', True), (self.artifact, 'name', 'unsigned'),
                               (self.artifact['workflow_run'], 'id', 12), (self.artifact['workflow_run'], 'head_repository_id', 1)]:
            with self.subTest(field=key), patch.dict(data, {key: bad}), self.assertRaises(ValueError):
                self.identify()
        self.jobs['jobs'].append(dict(name='latest', conclusion='success'))
        with self.assertRaises(ValueError):
            self.identify()

    def test_archive_mismatch_and_unexpected_members(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            archive = folder / 'candidate.zip'
            with zipfile.ZipFile(archive, 'w') as z:
                for name in aa.FILES:
                    z.writestr(name, name)
                z.writestr('../extra', 'unexpected')
            with self.assertRaisesRegex(ValueError, 'digest mismatch'):
                aa.extract(archive, 'a' * 64, folder)
            with self.assertRaisesRegex(ValueError, 'members'):
                aa.extract(archive, aa.hashlib.sha256(archive.read_bytes()).hexdigest(), folder)

    def test_mismatch_same_commit_different_apk(self):
        with patch.object(aa, 'local_assets', return_value=({aa.APK: (15, 'a' * 64)}, '')):
            with self.assertRaisesRegex(ValueError, 'device-tested APK'):
                aa.verify_assets(None, 'b' * 64, self.sha, {})

    def test_only_pinned_certificate_with_both_schemes(self):
        pin = 'c' * 64
        report = ('Number of signers: 1\nSigner #1 certificate SHA-256 digest: ' + pin + '\n'
                  'Verified using v2 scheme (APK Signature Scheme v2): true\n'
                  'Verified using v3 scheme (APK Signature Scheme v3): true\n')
        aa.verify_signature(report, pin)
        for bad in (report.replace(pin, 'b' * 64), report.replace('true', 'false'), report.replace(': 1', ': 2')):
            with self.assertRaises(ValueError):
                aa.verify_signature(bad, pin)

    def test_workflow_separation(self):
        path = aa.ROOT / '.github/workflows'
        build = (path / 'refra-pro-latest.yml').read_text()
        release = (path / 'refra-pro-publish.yml').read_text()
        self.assertNotRegex(build, 'contents: write|publish_latest|publish_latest.py')
        self.assertNotRegex(release, 'gradlew|sign.sh|secrets\\.|workflow_call|refra-pro-release.yml')
        self.assertIn('default: true', release)
        self.assertIn('needs: verify', release)
        self.assertIn('REFRA_ACCEPTED_APK', release)
        self.assertNotIn('contents: write', release.split('\n  publish:')[0])
