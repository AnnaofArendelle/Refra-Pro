import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import ai_conflict
import common
import promotion
import report
import upstream_sync
import validate
import test_upstream_sync as fixture


class IsolatedPromotion(unittest.TestCase):
    setUp = fixture.IsolatedGit.setUp
    write = fixture.IsolatedGit.write
    git = fixture.IsolatedGit.git
    commit = fixture.IsolatedGit.commit
    prepare = fixture.IsolatedGit.prepare

    def test_only_pure_version_bump_is_reconciled(self):
        path = 'app/androidApp/build.gradle.kts'
        self.write(path, '        versionCode = 60201\n        versionName = "6.0.2"\n')
        self.commit('old upstream')
        self.base.update(commit=self.git('rev-parse', 'HEAD'), refra_pro_tag='6.0.2-pro.1')
        self.git('switch', '-c', 'new-upstream')
        self.write(path, '        versionCode = 60301\n        versionName = "6.0.3"\n')
        self.commit('new release')
        self.commit_id = self.git('rev-parse', 'HEAD')
        self.git('tag', '-f', '6.0.3')
        self.git('switch', 'main')
        self.write(path, '// REFRA_PRO_HOOK_BEGIN H2\n        versionCode = 60201001\n        versionName = refraProVersionName ?: "6.0.2-pro.1"\n')
        self.commit('our fork')
        result = self.prepare()
        self.assertEqual(result['status'], 'MERGED')
        text = self.git('show', result['tip'] + ':' + path)
        self.assertIn('60301001', text)
        self.assertIn('6.0.3-pro.1', text)
        self.assertEqual(self.git('status', '--porcelain'), '')
        self.assertIn('6.0.2-pro.1', (self.repo / path).read_text())

    def test_device_acceptance_must_pin_trusted_implementation(self):
        head = self.git('rev-parse', 'HEAD')
        with self.assertRaises(ValueError):
            common.require_device_acceptance(self.repo, head, head)
        os.environ['REFRA_OVERWRITE_ACCEPTED_SHA'] = head
        with self.assertRaisesRegex(ValueError, 'overwrite implementation'):
            common.require_device_acceptance(self.repo, head, head)
        self.write('pro/app/src/test/java/dev/refrapro/app/OverwriteTransactionTest.kt', 'test')
        self.commit('tests')
        head = self.git('rev-parse', 'HEAD')
        os.environ['REFRA_OVERWRITE_ACCEPTED_SHA'] = head
        common.require_device_acceptance(self.repo, head, head)
        self.write('pro/app/source.kt', 'unverified')
        self.commit('unverified change')
        with self.assertRaisesRegex(ValueError, 'Device-tested'):
            common.require_device_acceptance(self.repo, head, self.git('rev-parse', 'HEAD'))

    def test_branch_race_never_rewinds_or_overwrites(self):
        head = self.git('rev-parse', 'HEAD')
        self.git('push', 'origin', 'main')
        tip = self.prepare(push=True)['tip']
        self.write('other', 'concurrent update')
        self.commit('another change')
        current = self.git('rev-parse', 'HEAD')
        self.git('push', 'origin', 'main')
        with self.assertRaises(ValueError):
            promotion.advance(self.repo, 'main', head, tip)
        with self.assertRaisesRegex(ValueError, 'history rewrite'):
            promotion.advance(self.repo, 'main', current, tip)
        self.assertEqual(self.git('ls-remote', 'origin', 'refs/heads/main').split()[0], current)

    def test_publication_failure_can_resume_then_update_baseline_only(self):
        old = self.git('rev-parse', 'HEAD')
        self.git('push', 'origin', 'main')
        tip = self.prepare(push=True)['tip']
        tag = '6.0.3-pro.1'
        record = dict(self.base, tag='6.0.3', commit=self.commit_id, refra_pro_tag=tag)
        os.environ['SIGNED_SHA256'] = 'c' * 64
        def remote():
            return self.git('ls-remote', 'origin', 'refs/heads/main').split()[0]
        with (patch.object(promotion, 'ROOT', self.repo),
              patch.object(promotion, 'local_assets', return_value=({promotion.APK: (100, 'c' * 64)}, 'notes')),
              patch.object(promotion, 'releases', side_effect=[None, {'id': 1}]),
              patch.object(promotion, 'tag_commit', side_effect=[None, tip, tip]),
              patch.object(promotion, 'api', return_value={'id': 1}),
              patch.object(promotion, 'publish', side_effect=[ValueError('network'), {'status': 'ALREADY_PUBLISHED', 'release_id': 1}])):
            with self.assertRaisesRegex(ValueError, 'network'):
                promotion.promote('a/b', 'main', old, tip, record, self.root, False)
            self.assertEqual(remote(), tip)
            self.assertEqual(json.loads(self.git('show', tip + ':upstream-base.json')), self.base)
            promotion.promote('a/b', 'main', tip, tip, record, self.root, False)
            self.assertEqual(self.git('diff', '--name-only', tip, remote()), 'upstream-base.json')
            self.assertEqual(json.loads(self.git('show', remote() + ':upstream-base.json')), record)

    def test_ai_proposal_only_edits_markers_in_the_pinned_sync_branch(self):
        self.write(self.gate, 'fork\n')
        self.commit('fork')
        tip = self.prepare(push=True)['tip']
        branch, files, hunks, upstream = ai_conflict.conflict(self.repo, tip, '6.0.3')
        self.assertEqual((branch, upstream), (self.branch, self.commit_id))
        self.assertEqual(len(hunks), 1)
        self.assertEqual(ai_conflict.patch(files, ['suggestion']), {self.gate: 'suggestion\n'})
        for invalid in [[], ['<<<<<<< one'], {'path': 'another file'}]:
            with self.assertRaises(ValueError):
                ai_conflict.patch(files, invalid)
        with self.assertRaisesRegex(ValueError, 'disabled'):
            ai_conflict.execute('suggest')


class Safety(unittest.TestCase):
    def test_release_only_overwrite_suite_mandatory(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            folder = root / 'pro/app/build/test-results/testDebugUnitTest'
            folder.mkdir(parents=True)
            tests = ''.join(f'<testcase classname="dev.refrapro.app.{name}"/>' for name in validate.TEST_CLASSES)
            xml = folder / 'TEST-gates.xml'
            xml.write_text('<testsuite>' + tests + '</testsuite>')
            with self.assertRaisesRegex(ValueError, 'OverwriteTransactionTest'):
                validate.require_test_results(root, release=True)
            from test_validate import retention_reports
            retention_reports(root)
            xml = folder / 'TEST-dev.refrapro.app.OverwriteTransactionTest.xml'
            tests = ''
            extra = validate.RETENTION_CASES['dev.refrapro.app.OverwriteTransactionTest'][2]
            cases = sorted(validate.OVERWRITE_CASES)
            def report_for(methods, skipped=False):
                return '<testsuite>' + tests + ''.join(
                    f'<testcase classname="dev.refrapro.app.OverwriteTransactionTest" name="{method}">'
                    + ('<skipped/>' if skipped else '') + '</testcase>' for method in sorted(set(methods) | extra)
                ) + '</testsuite>'
            xml.write_text(report_for(cases[:1]))
            with self.assertRaisesRegex(ValueError, 'Missing overwrite fault cases'):
                validate.require_test_results(root, release=True)
            xml.write_text(report_for(cases))
            validate.require_test_results(root, release=True)
            xml.write_text(report_for(cases, skipped=True))
            with self.assertRaisesRegex(ValueError, 'Skipped'):
                validate.require_test_results(root, release=True)

    def test_only_matching_bot_issues_closed_after_publication(self):
        tag, published = '6.0.3', '6.0.3-pro.1'
        normal = {'number': 1, 'title': '[upstream-sync] 6.0.3 · 需要人工处理', 'user': {'login': 'github-actions[bot]'}}
        unrelated = [dict(normal, user={'login': 'human'}), dict(normal, title='unrelated'),
                     dict(normal, title='[upstream-sync] 6.0.3 · post-release'), dict(normal, pull_request={})]
        release = {'tag_name': published, 'draft': False, 'prerelease': False}
        with patch.object(report, 'api', side_effect=[release, [normal] + unrelated, [], {}, {}]) as api:
            report.close_issues('repos/a/b', tag, published)
            self.assertEqual(api.call_count, 5)
            api.assert_called_with('repos/a/b/issues/1', 'PATCH', {'state': 'closed', 'state_reason': 'completed'})
        with patch.object(report, 'api', return_value=dict(release, draft=True)):
            with self.assertRaises(ValueError):
                report.close_issues('repos/a/b', tag, published)

    def test_ai_workflow_has_no_publication_or_signing_path(self):
        workflow = (common.ROOT / '.github/workflows/refra-pro-ai.yml').read_text()
        self.assertIn("vars.AI_CONFLICT_ASSIST == 'true'", workflow)
        self.assertNotRegex(workflow, 'REFRA_KEY|REFRA_STORE|promote|publish_latest|pull_request_target|issues: write')
        self.assertNotIn('secrets.', workflow.split('\n  draft:\n')[1])
        self.assertNotIn(': write', workflow.split('\n  validate:\n')[1])


if __name__ == '__main__':
    unittest.main()
