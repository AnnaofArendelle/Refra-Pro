import contextlib
import io
import json
import os
import re
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import common
import report
import validate


def retention_reports(root):
    for name, (module, target, methods) in validate.RETENTION_CASES.items():
        directory = root / module / 'build/test-results' / target
        directory.mkdir(parents=True, exist_ok=True)
        tests = set(methods)
        if name.endswith('.OverwriteTransactionTest'):
            tests.update(validate.OVERWRITE_CASES)
        (directory / f'TEST-{name}.xml').write_text('<testsuite>' + ''.join(
            f'<testcase classname="{name}" name="{method}"/>' for method in tests) + '</testsuite>')


class StaticChecks(unittest.TestCase):
    def test_pruning_and_stress_reports_are_required(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            retention_reports(root)
            validate.require_retention_results(root)
            report = next(root.rglob('TEST-*PrunedUploadDedupTest.xml'))
            original = report.read_text()
            for invalid in ('<testsuite/>', original.replace('/>', '><skipped/></testcase>')):
                report.write_text(invalid)
                with self.assertRaises(ValueError):
                    validate.require_retention_results(root)

    def test_hooks_are_present(self):
        ok, detail = validate.stage_hooks(ROOT)
        self.assertTrue(ok, detail)
        self.assertEqual(set(detail), {f'H{i}' for i in range(1, 11)})

    def test_missing_end_and_renamed_hook(self):
        def read(name):
            if name == validate.HOOKS['H6']:
                raise FileNotFoundError(name)
            return (ROOT / name).read_text().replace('REFRA_PRO_HOOK_END H1\n', '')
        status = common.anchor_status(read)
        self.assertEqual(status['H6'], 'MISSING')
        self.assertEqual(status['H1'], 'ANCHOR_MOVED')
        self.assertEqual(status['H10'], 'FOUND')

    def test_webdav_has_no_direct_upload_read(self):
        ok, detail = validate.stage_webdav(ROOT)
        self.assertTrue(ok, detail)

    def test_bypasses_are_rejected(self):
        original = validate.source
        for old, replacement in [('ProAndroidGate.beforePut(', 'ignore('), ('"execute"', '"skipped"'),
                                 ('openLocalUpload(', 'openInputStream ('), ('.upload(', '.upload(x); client.upload(')]:
            with self.subTest(old=old), patch.object(validate, 'source', side_effect=lambda r, n: original(r, n).replace(old, replacement)):
                self.assertFalse(validate.stage_webdav(ROOT)[0])

    def test_variant_coverage(self):
        variants = {(s.split(':')[0], task) for s in validate.SHARDS if s != 'tests' for task in validate.tasks(s)}
        self.assertEqual(len(variants), 80)
        self.assertIn(('offline', ':app:androidApp:assembleUniversalWithMLRelease'), variants)
        self.assertIn(':pro:app:testDebugUnitTest', validate.tasks('tests'))

    def test_missing_or_skipped_test_cannot_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            candidate = Path(tmp)
            folder = candidate / 'pro/app/build/test-results/debug'
            folder.mkdir(parents=True)
            with self.assertRaisesRegex(ValueError, 'Missing mandatory'):
                validate.require_test_results(candidate)
            xml = '<testsuite>' + ''.join(f'<testcase classname="app.{n}"/>' for n in validate.TEST_CLASSES) + '</testsuite>'
            path = folder / 'TEST-gates.xml'
            path.write_text(xml)
            retention_reports(candidate)
            validate.require_test_results(candidate)
            path.write_text(xml.replace('/>', '><skipped/></testcase>', 1))
            with self.assertRaisesRegex(ValueError, 'Skipped/failed'):
                validate.require_test_results(candidate)

    def test_opt_in_promotion_workflow(self):
        text = (ROOT / '.github/workflows/upstream-sync.yml').read_text()
        jobs = re.split(r'^  ([a-z-]+):\n', text.split('\njobs:\n')[1], flags=re.M)
        permissions = dict(zip(jobs[1::2], jobs[2::2]))
        for permission, expected in [('issues', {'conflict-report', 'failure-report'}),
                                     ('contents', {'sync', 'promote'}), ('pull-requests', {'conflict-report'})]:
            self.assertEqual({j for j, spec in permissions.items() if f'{permission}: write' in spec}, expected)
        self.assertEqual({j for j, spec in permissions.items() if 'secrets.' in spec}, {'sign'})
        for name in ('sign', 'promote'):
            self.assertIn("vars.UPSTREAM_AUTO_RELEASE == 'true'", permissions[name])
            self.assertIn("needs.plan.outputs.release == '--release'", permissions[name])
            self.assertNotIn('path: candidate', permissions[name])
        self.assertIn('needs.verify.result', permissions['sign'])
        self.assertIn('needs.sign.outputs.artifact', permissions['promote'])
        self.assertNotRegex(text, r'pull_request_target|gradlew|gh release|git push|git merge|continue-on-error')
        for action in re.findall(r'uses: (\S+)', text):
            self.assertRegex(action, r'@[a-f0-9]{40}$')


class Reporting(unittest.TestCase):
    def test_tag_label_and_repeat(self):
        self.assertEqual(report.issue_label('v6.0.3'), 'upstream-tag:6.0.3')
        issue = {'number': 7, 'title': '[upstream-sync] 6.0.3 · 需要人工处理', 'user': {'login': 'github-actions[bot]'}}
        labels = [{'name': name} for name in ('upstream-sync', 'upstream-tag:6.0.3')]
        with patch.object(report, 'api', side_effect=[labels, [issue], issue]) as api:
            report.issue('repos/a/b', '6.0.3', 'updated')
            api.assert_called_with('repos/a/b/issues/7', 'PATCH', {'body': 'updated'})

    def test_create_draft_only(self):
        with patch.object(report, 'api', side_effect=[[], {}]) as api:
            report.draft('repos/a/b', 'a/b', 'branch', 'main', '6.0.3', 'report')
            self.assertTrue(api.call_args.args[2]['draft'])

    def test_dry_run_does_not_write_or_render_injected_markup(self):
        env = {'GITHUB_REPOSITORY': 'a/b', 'GITHUB_RUN_ID': '1', 'SYNC_TAG': '6.0.3',
               'SYNC_REPORT': json.dumps({'file': '```\n@everyone <h1> ::warning::'})}
        with patch.dict(os.environ, env, clear=True), patch.object(report, 'api') as api, contextlib.redirect_stdout(io.StringIO()) as log:
            report.report('failure', dry_run=True)
            api.assert_not_called()
            self.assertNotIn('@everyone', log.getvalue())
            self.assertNotIn('<h1>', log.getvalue())


if __name__ == '__main__':
    unittest.main()
