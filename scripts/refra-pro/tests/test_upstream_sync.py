import hashlib
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import common
import upstream_sync as sync
import validate


class Discovery(unittest.TestCase):
    def setUp(self):
        # Test report helpers cannot write to Actions output files.
        env = patch.dict(os.environ, {'GITHUB_OUTPUT': '', 'GITHUB_STEP_SUMMARY': ''})
        env.start()
        self.addCleanup(env.stop)

    def test_stable_only(self):
        for value in ['nightly', '1.0.0-beta', 'v1.2', 'v01.0.3', 'v1.1.1\n', '../6.0.3', '1.1.1;echo bad']:
            with self.assertRaises(ValueError):
                common.version(value)
        self.assertEqual(common.version('v6.0.3'), (6, 0, 3))

    def test_annotated_tag_and_unchanged(self):
        base = {'tag': '6.0.2', 'commit': '1' * 40}
        release = {'tag_name': '6.0.2', 'draft': False, 'prerelease': False}
        annotated = {'object': {'type': 'tag', 'sha': '2' * 40}}
        obj = {'object': {'type': 'commit', 'sha': base['commit']}}
        with patch.object(sync, 'api', side_effect=[release, annotated, obj]):
            self.assertEqual(sync.plan(base)['status'], 'UP_TO_DATE')
        with patch.object(sync, 'api', side_effect=[release, {'object': {'type': 'commit', 'sha': '3' * 40}}]):
            with self.assertRaisesRegex(ValueError, 'moved'):
                sync.plan(base)
        with patch.object(sync, 'api', return_value=dict(release, draft=True)):
            with self.assertRaises(ValueError):
                sync.plan(base)


class IsolatedGit(unittest.TestCase):
    """Temporary clones only, even if launched in a dirty CI checkout or Git hook."""
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        env = patch.dict(os.environ, {'HOME': str(self.root), 'PATH': os.environ['PATH'],
                                     'GIT_CONFIG_NOSYSTEM': '1', 'GIT_ALLOW_PROTOCOL': 'file',
                                     'GIT_AUTHOR_NAME': 'Test', 'GIT_COMMITTER_NAME': 'Test',
                                     'GIT_AUTHOR_EMAIL': 'test@example.invalid', 'GIT_COMMITTER_EMAIL': 'test@example.invalid'},
                         clear=True)
        env.start()
        self.addCleanup(env.stop)
        self.repo = self.root / 'trusted'
        self.repo.mkdir()
        self.git('init', '-b', 'main')
        self.gate = common.MANIFEST['hooks'][5]['file']
        for name, text in [('LICENSE', 'approved'), ('app/androidApp/build.gradle.kts', 'versionCode = 60201\n'),
                           (self.gate, 'base\n')]:
            self.write(name, text)
        self.commit('base')
        self.base = {'commit': self.git('rev-parse', 'HEAD'), 'tag': '6.0.2', 'upstream_repo': common.REPO,
                     'refra_pro_version_code': 60201001, 'license_digest': hashlib.sha256(b'approved').hexdigest()}
        self.git('switch', '-c', 'upstream')
        self.write(self.gate, 'upstream\n')
        self.write('app/androidApp/build.gradle.kts', 'versionCode = 60301\n')
        self.commit('new upstream')
        self.commit_id = self.git('rev-parse', 'HEAD')
        self.git('tag', '-a', '6.0.3', '-m', 'annotated')
        self.git('switch', 'main')
        self.write('upstream-base.json', json.dumps(self.base))
        self.commit('fork')
        self.origin = self.root / 'origin.git'
        self.git('init', '--bare', str(self.origin))
        self.git('remote', 'add', 'origin', str(self.origin))
        self.branch = common.branch_name('6.0.3', self.commit_id)

    def git(self, *args):
        self.repo.relative_to(self.root)
        return subprocess.run(['git', *args], cwd=self.repo, capture_output=True, text=True, check=True).stdout.strip()

    def write(self, name, text):
        target = self.repo / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text)

    def commit(self, message):
        self.git('add', '.')
        self.git('commit', '-m', message)

    def prepare(self, **kwargs):
        return sync.prepare(self.repo, self.base, '6.0.3', self.commit_id, upstream=str(self.repo), **kwargs)

    def test_conflict_remote_resolution_resume_and_validate(self):
        self.write(self.gate, 'fork\n')
        self.commit('fork variation')
        trusted = self.git('rev-parse', 'HEAD')
        result = self.prepare(push=True)
        self.assertEqual(result['status'], 'CONFLICT')
        self.assertEqual(result['hook_status']['H6'], 'CONFLICTED')
        self.assertIn('H6', result['upstream_diff'])
        self.assertEqual(result['conflicted_files'], [self.gate])
        self.assertEqual(self.git('rev-parse', 'HEAD'), trusted)
        self.assertEqual(self.git('status', '--porcelain'), '')
        self.assertIn('<<<<<<<', self.git('show', result['tip'] + ':' + self.gate))
        self.assertEqual(self.git('rev-parse', result['tip'] + '^2'), self.commit_id)
        self.git('switch', '-c', self.branch, result['tip'])
        self.write(self.gate, 'human resolution\n')
        self.commit('resolve by hand')
        tip = self.git('rev-parse', 'HEAD')
        self.git('push', 'origin', self.branch)
        self.git('switch', 'main')
        self.assertEqual(self.prepare(push=True, dry_run=True)['status'], 'WOULD_RESUME')
        with patch.object(sync, 'git', wraps=common.git) as calls:
            result = self.prepare(push=True)
        self.assertEqual(result['status'], 'RESUME')
        self.assertEqual(tip, result['tip'])
        self.assertTrue({'push', 'commit-tree', 'update-ref', 'merge', 'merge-tree', 'switch', 'reset'}.isdisjoint(
            c.args[1] for c in calls.call_args_list))
        candidate = self.root / 'candidate'
        self.git('worktree', 'add', '--detach', str(candidate), result['tip'])
        # Validation actually inspects the human tip. Deliberately missing anchors must fail closed.
        with patch.object(validate, 'ROOT', self.repo), patch.object(validate, 'stage_webdav', return_value=(True, [])):
            report = validate.audit(candidate, trusted, self.commit_id, result['tip'])
        self.assertEqual(report['tip'], tip)
        self.assertFalse(report['passed'])
        self.assertFalse(report['checks']['conflict-markers'])
        self.assertIn('H6:ANCHOR_MOVED', report['checks']['hooks'])
        self.assertEqual((candidate / self.gate).read_text(), 'human resolution\n')

    def test_dry_run_then_clean_and_repeat(self):
        state = self.git('show-ref')
        self.assertEqual(self.prepare(dry_run=True)['status'], 'WOULD_MERGE')
        self.assertEqual(state, self.git('show-ref'))
        result = self.prepare()
        self.assertEqual(result['status'], 'MERGED')
        self.assertEqual(result['version_code_proposal'], 60301001)
        self.assertEqual(result['pro_tag_proposal'], '6.0.3-pro.1')
        self.assertEqual(self.prepare()['tip'], result['tip'])
        self.assertEqual(self.git('branch', '--show-current'), 'main')
        self.assertEqual(self.git('status', '--porcelain'), '')

    def test_wrong_ancestry_does_not_overwrite(self):
        self.git('branch', self.branch)
        state = self.git('show-ref')
        with self.assertRaisesRegex(ValueError, 'lacks'):
            self.prepare()
        self.assertEqual(state, self.git('show-ref'))

    def test_moved_tag_or_bad_commit_blocked(self):
        self.commit_id = self.base['commit']
        with self.assertRaisesRegex(ValueError, 'moved'):
            self.prepare()
        with self.assertRaisesRegex(ValueError, 'failed'):
            validate.changed(self.repo, '9' * 40, self.commit_id)

    def test_freeup_licenses_dependencies_and_new_sinks(self):
        old = self.git('rev-parse', 'HEAD')
        for path in ['app/x/FreeUpSpaceWorker.kt', 'docs/NOTICE', 'app/x/build.gradle.kts', 'scripts/refra-pro/test', 'app/x/New.kt']:
            self.write(path, 'other . upload (file)\n')
        self.commit('must not pass')
        result = validate.review_changes(self.repo, old, self.git('rev-parse', 'HEAD'), ['LICENSE'])
        self.assertTrue(all(result.values()), result)
        self.assertEqual(set(result['dependency-license-review']), {'app/x/build.gradle.kts', 'docs/NOTICE', 'LICENSE'})


if __name__ == '__main__':
    unittest.main()
