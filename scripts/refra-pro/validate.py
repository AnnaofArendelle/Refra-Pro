#!/usr/bin/env python3
"""One entry point for local audits, offline/online APK builds and mandatory host tests."""
from __future__ import annotations

import argparse
import itertools
import shutil
import json
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

from common import (ROOT, MANIFEST, anchor_status, emit, git, outputs, read_base,
                    require, safe, sha, require_device_acceptance)

HOOKS = {h['id']: h['file'] for h in MANIFEST['hooks']}
ABI = ('Arm64-v8a', 'Armeabi-v7a', 'X86_64', 'X86', 'Universal')
SHARDS = ['tests'] + [f'{mode}:{abi}' for mode in ('online', 'offline') for abi in ABI]
TEST_CLASSES = ('AreaResizeTest', 'VideoPlannerTest', 'UploadEligibilityTest', 'KeepPolicyTest', 'FreeUpSpaceVerificationConcurrencyTest',
                'FreeUpSpaceKeptByAgeTest', 'FreeUpSpacePathCandidatesTest', 'FreeUpSpaceScanOutcomeTest')


# Explicit release contract: one successful testcase cannot stand in for the recovery matrix.
OVERWRITE_CASES = frozenset((
    'deathBeforeWritingPreservesOriginalAndDoesNotResumeUnconfirmedWork',
    'missingConsentOrChangedConfirmationCannotReachTruncate',
    'sourceChangedJustBeforeOpeningIsNotReplaced',
    'diskFullAtEveryOutputPrefixRollsBackImmediately',
    'deathAfterTruncateOrShortWriteRecoversOnNextStart',
    'crashAtVerifyOrCommitNeverDoubleWrites',
    'completeWriteBeforeCrashMustBeVerifiedAgain',
    'badPostwriteMetadataRollsBack',
    'revokedWriteGrantNeverExpiresSoleBackupAndReauthorizationRecovers',
    'crashDuringRollbackRestoresFromUntouchedQuarantine',
    'foreignContentAfterCrashIsNeverOverwrittenAndCanExport',
    'manualUndoOfChangedOrInaccessibleOutputRefusesAndRetainsBackup',
    'manualRestorationResumesAfterDeath',
    'thirtyDayCleanupRequiresProvenLiveResult',
    'corruptJournalNeverAuthorizesRestoreOrGarbageCollection',
    'damagedQuarantineNeverOverwritesAGoodResult',
))

# These methods must actually execute on the declared test target. A class name alone
# is not evidence that the stress and post-pruning paths ran.
RETENTION_CASES = {
    'dev.refrapro.regression.PrunedUploadDedupTest': ('app/commonApp', 'testAndroidHostTest', {
        'pruningPreservesPublishingGuardAndDuplicateBlock'}),
    'dev.refrapro.app.BatchPagerTest': ('pro/app', 'testDebugUnitTest', {'stress3000', 'stress5000'}),
    'dev.refrapro.app.ProBadgeCacheTest': ('pro/app', 'testDebugUnitTest', {
        'boundedAccessOrderAndInvalidation', 'observerBurstOnlyRefreshesSubscribedId',
        'invalidationCancelsVerificationAndMissingRowsFailClosed'}),
    'dev.refrapro.app.OverwriteTransactionTest': ('pro/app', 'testDebugUnitTest', {
        'maintenanceRejectsConcurrentRecoveryAndReusedMediaIdEvenWithIdenticalBytes',
        'coldRecoveryDoesNotExpireAndUnlinkFailureRetriesWithoutMediaWrites',
        'legacyExpiredWithBackupRechecksFingerprintAndPendingBeforeRetry'}),
}


def require_retention_results(candidate):
    for name, (module, target, methods) in RETENTION_CASES.items():
        report = candidate / module / 'build/test-results' / target / f'TEST-{name}.xml'
        require(report.is_file() and not report.is_symlink(), 'Missing retention report: ' + name)
        seen = set()
        for case in ET.parse(report).iter('testcase'):
            method = (case.get('name') or '').removesuffix('()')
            require(case.get('classname') == name and method and method not in seen,
                    'Unexpected or duplicate test in ' + name)
            require(not any(case.find(t) is not None for t in ('skipped','failure','error')),
                    'Invalid retention result: ' + method)
            seen.add(method)
        require(methods <= seen, 'Missing retention cases: ' + ', '.join(sorted(methods - seen)))


def source(root, name):
    path = root / name
    require(path.resolve() == path, 'Symbolic link in checked source path')
    return path.read_text()


def stage_hooks(candidate, trusted=ROOT):
    status = anchor_status(lambda name: source(candidate, name))
    return all(value == 'FOUND' for value in status.values()), status


def stage_webdav(candidate):
    provider = source(candidate, HOOKS['H6'])
    worker = source(candidate, HOOKS['H5'])
    # Conservative scan: indirect / new sinks and renamed functions require human review.
    def code(text):
        return re.sub(r'\s+', '', re.sub(r'/\*.*?\*/|//[^\n]*', '', text, flags=re.S))
    p, w = code(provider), code(worker)
    errors = []
    for start, end in [('funuploadAsset(', 'funcopyToAlbum('), ('funwriteCopyAsset(', 'funremoteFileExists(')]:
        chunk = p.partition(start)[2].partition(end)[0]
        sequence = [chunk.find(token) for token in ('openLocalUpload(', 'ProAndroidGate.beforePut(', '.upload(')]
        if min(sequence) < 0 or not sequence[0] < sequence[1] < sequence[2]:
            errors.append(start + ' missing ordered snapshot / pre-PUT guard')
    if p.count('.upload(') != 2 or re.search(r'open(InputStream|FileDescriptor|TypedAssetFileDescriptor)\(|FileInputStream\(|\.inputStream\(', p):
        errors.append('Unexpected local read or number of uploads')
    if p.count('openAssetFileDescriptor(') > 1 or (p.count('openAssetFileDescriptor(') and '?.use{it.length}' not in p):
        errors.append('Unexpected asset descriptor read')
    if ('ProAndroidGate.stage(context,request,file)' not in p or 'ProAndroidGate.check(providerType.name,request,"copy"' not in p):
        errors.append('Provider staging or remote copy precheck was removed')
    if 'ProAndroidGate.check(' not in w or '"queue"' not in w or '"verify"' not in w or 'gatedCandidates' not in w:
        errors.append('Queue or execution gate missing')
    if not (0 <= w.find('"execute"') < w.find('task.provider.verifyRemoteContent(')):
        errors.append('Execution check must precede remote verification')
    return not errors, errors


def changed(repo, base, tip):
    # Git errors must never produce an empty (passing) diff. Include both sides of renames.
    return git(repo, 'diff', '--no-ext-diff', '--no-renames', '--name-only', '-z',
               sha(base), sha(tip), '--').rstrip('\0').split('\0') if base != tip else []


def review_changes(candidate, base, tip, upstream_files):
    paths = list(filter(bool, changed(candidate, base, tip)))
    protected = (*MANIFEST['protected_paths'], 'scripts/native', 'buildSrc', 'gradle/wrapper', 'gradlew', 'gradlew.bat', 'scripts/signing',
                 'gradle/gradle-daemon-jvm.properties', 'gradle.properties', 'app.properties')
    results = {'protected-paths': [], 'freeup-unchanged': [], 'dependency-license-review': [], 'webdav-sinks': []}
    for name in paths:
        if any(name == p or name.startswith(p + '/') for p in protected):
            results['protected-paths'].append(safe(name))
        if name in MANIFEST['freeup_paths'] or 'FreeUpSpace' in name or '/cloud/ui/space/' in name:
            results['freeup-unchanged'].append(safe(name))
        if name.endswith(('.gradle', '.gradle.kts', '.versions.toml', '.lock', '.lockfile', '.aar', '.jar')) or name.startswith('plugins/'):
            # A version-only edit in the APK module is expected on every upstream update.
            patch = git(candidate, 'diff', '-U0', '--no-ext-diff', '--no-textconv', base, tip, '--', ':(literal)' + name)
            edits = [s[1:].strip() for s in patch.splitlines() if s.startswith(('+', '-')) and not s.startswith(('+++', '---'))]
            if (name != HOOKS['H2'] or not edits or
                    any(not re.fullmatch(r'version(?:Code|Name)\s*=\s*(?:[0-9]+|(?:refraProVersionName \?: )?"[0-9.a-z-]+")', s) for s in edits)):
                results['dependency-license-review'].append(safe(name))
        if name.endswith(('.kt', '.java')) and 'Test/' not in name:
            # Fail closed on changed transport or queue semantics, even when an anchor survives.
            if (name == HOOKS['H5'] or any('/src/' + kind + '/' in name for kind in
                                          ('webdav', 'genericwebdav', 'owncloud', 'nextcloud'))):
                results['webdav-sinks'].append(safe(name))
            else:
                patch = git(candidate, 'diff', '-U0', '--no-ext-diff', '--no-textconv', base, tip, '--', ':(literal)' + name)
                if re.search(r'^\+.*(?:WebDavClient|\.\s*upload\s*\(|\.\s*put\s*\(.*asRequestBody|"PUT")', patch, re.M):
                    results['webdav-sinks'].append(safe(name))
    # Check the raw upstream span too: resolving a conflict by dropping a changed license must not hide it.
    for name in sorted(set(upstream_files + paths)):
        if name in MANIFEST['license_files'] or re.search(r'(?i)(?:licen[cs]e|notice|copying|third[-_]?party|sbom)', name):
            results['dependency-license-review'].append(safe(name))
    return results


def audit(candidate, base, upstream=None, expected_tip=None):
    trusted = read_base(ROOT)
    tip = sha(git(candidate, 'rev-parse', 'HEAD'))
    require(not expected_tip or tip == sha(expected_tip), 'Candidate SHA mismatch')
    require(sha(git(ROOT, 'rev-parse', 'HEAD')) == sha(base), 'Use the trusted checkout at the requested base SHA')
    require(not git(candidate, 'status', '--porcelain', '--untracked-files=normal'), 'Dirty candidate checkout')
    require(git(candidate, 'merge-base', trusted['commit'], tip) == trusted['commit'], 'Missing recorded baseline')
    upstream_files = []
    if upstream:
        require(git(candidate, 'merge-base', sha(upstream), tip) == upstream, 'Upstream not in candidate history')
        upstream_files = changed(candidate, trusted['commit'], upstream)
    elif base != tip:
        raise ValueError('Supply the upstream SHA for sync candidates')
    require(not git(candidate, 'log', '-1', '--format=%s').startswith('WIP: unresolved Refra Pro sync '),
            'Resolve and commit all conflicts before retrying')
    markers = git(candidate, 'grep', '-Il', '-E', '^(<<<<<<< |>>>>>>> |[|]{7} )', tip, '--', '.', codes=(0, 1))
    checks = {'conflict-markers': [safe(s) for s in markers.splitlines()]}
    ok, statuses = stage_hooks(candidate)
    checks['hooks'] = [] if ok else [k + ':' + v for k, v in statuses.items() if v != 'FOUND']
    checks.update(review_changes(candidate, base, tip, upstream_files))
    checks['webdav-no-bypass'] = stage_webdav(candidate)[1]
    config = source(candidate, HOOKS['H2'])
    checks['unsigned'] = [] if ('if (refraProUnsigned)' in config and 'signingConfig = null' in config) else ['H10 not connected']
    checks['variant-list'] = [] if all('"' + arch.lower() + '" to ' in config for arch in ABI) else ['ABI list changed']
    return {'base': base, 'tip': tip, 'upstream': upstream, 'hooks': statuses, 'checks': checks,
            'passed': not any(checks.values())}


def tasks(shard):
    require(shard in SHARDS, 'Unknown validation shard')
    if shard == 'tests':
        return [':pro:engine:testDebugUnitTest', ':pro:app:testDebugUnitTest', ':app:commonApp:testAndroidHostTest']
    _, abi = shard.split(':')
    return [f':app:androidApp:assemble{abi}{ml}{kind}' for ml, kind in itertools.product(
        ('NoML', 'WithML'), ('Debug', 'Staging', 'Release', 'Gplay'))]


def require_test_results(candidate, release=False):
    required = set(TEST_CLASSES)
    if release:
        required.add('OverwriteTransactionTest')
    seen = set()
    overwrite_seen = set()
    for module in ('pro/engine', 'pro/app', 'app/commonApp'):
        for report in (candidate / module / 'build/test-results').glob('*/TEST-*.xml'):
            for case in ET.parse(report).iter('testcase'):
                name = case.get('classname', '').split('.')[-1]
                if name in required:
                    if name == 'OverwriteTransactionTest':
                        require(module == 'pro/app' and report.parent.name == 'testDebugUnitTest' and
                                case.get('classname') == 'dev.refrapro.app.OverwriteTransactionTest',
                                'Unexpected overwrite test provenance')
                        method = (case.get('name') or '').removesuffix('()')
                        require(method and method not in overwrite_seen, 'Duplicate or unnamed overwrite test')
                        overwrite_seen.add(method)
                    require(not any(case.find(t) is not None for t in ('skipped', 'failure', 'error')), 'Skipped/failed: ' + name)
                    seen.add(name)
    require(seen == required, 'Missing mandatory test results: ' + ', '.join(sorted(required - seen)))
    require_retention_results(candidate)
    if release:
        require(OVERWRITE_CASES <= overwrite_seen, 'Missing overwrite fault cases: ' + ', '.join(sorted(OVERWRITE_CASES - overwrite_seen)))


def build(candidate, shard, release=False):
    # Only call in a disposable runner; no signing credentials, GH token or job control files.
    env = {k: v for k, v in os.environ.items() if k in {
        'HOME', 'USER', 'PATH', 'LANG', 'JAVA_HOME', 'ANDROID_HOME', 'ANDROID_SDK_ROOT', 'TMPDIR', 'GRADLE_USER_HOME'}}
    config = candidate / 'app.properties'
    original = source(candidate, 'app.properties')
    require(original.count('OFFLINE=false') == 1, 'Unexpected network configuration')
    offline = shard.startswith('offline:')
    try:
        if offline:
            config.write_text(original.replace('OFFLINE=false', 'OFFLINE=true'))
        cmd = ['./gradlew', *tasks(shard), '-PrefraPro.unsigned=true', '--build-cache',
               '--no-daemon', '--console=plain', '--max-workers=2', '--no-configuration-cache']
        p = subprocess.run(cmd, cwd=candidate, env=env, timeout=18000)
        require(p.returncode == 0, 'Gradle failed in ' + shard + '; see job log')
        if shard == 'tests':
            require_test_results(candidate, release)
        if release and shard == 'online:Arm64-v8a':
            output = candidate / 'app/androidApp/build/outputs/apk/arm64-v8aNoML/release'
            files = list(output.glob('*.apk'))
            require(len(files) == 1 and files[0].resolve() == files[0], 'Missing or ambiguous ARM64 release')
            target = Path.cwd() / 'outgoing'
            target.mkdir()
            shutil.copyfile(files[0], target / 'unsigned.apk')
    finally:
        if offline:
            config.write_text(original)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--candidate', required=True, type=Path)
    parser.add_argument('--base', required=True, help='trusted default branch SHA')
    parser.add_argument('--tip')
    parser.add_argument('--upstream')
    parser.add_argument('--release', action='store_true', help='Require overwrite tests and stage ARM64 output for isolated signing')
    parser.add_argument('--stage', choices=['static', 'all', *SHARDS], default='all')
    parser.add_argument('--report-dir', type=Path)
    parser.add_argument('--dry-run', action='store_true')
    args = parser.parse_args()
    candidate = args.candidate.resolve()
    shards = SHARDS if args.stage == 'all' else ([] if args.stage == 'static' else [args.stage])
    result = {'passed': False}
    try:
        result = audit(candidate, args.base, args.upstream, args.tip)
        result['stage'] = args.stage
        if args.release:
            require(args.upstream and args.tip, 'Release mode requires pinned upstream and candidate')
            require_device_acceptance(candidate, args.base, args.tip)
            require(git(candidate, 'merge-base', args.base, args.tip) == args.base, 'Default branch moved')
            require((candidate / 'pro/app/src/test/java/dev/refrapro/app/OverwriteTransactionTest.kt').is_file(),
                    'Overwrite tests not implemented; publication blocked')
            require(not git(candidate, 'diff', '--name-only', args.base, args.tip, '--',
                            ':(glob)app/**/CloudDownload*.kt', ':(glob)app/**/FreeUpSpace*.kt'),
                    'Download or cleanup behavior changed')
            require(not git(candidate, 'log', '--format=%H', '--grep=^Refra Pro AI suggestion:', args.base + '..' + args.tip),
                    'AI suggestions cannot be auto-promoted')
        if args.dry_run:
            result['dry_run'] = True
            result['planned'] = {stage: tasks(stage) for stage in shards}
        elif result['passed']:
            if args.stage in ('all', 'static'):
                tests = subprocess.run([sys.executable, '-B', '-m', 'unittest', 'discover', '-s', 'scripts/refra-pro/tests'], cwd=ROOT)
                require(tests.returncode == 0, 'Automation script tests failed')
                index_test = ROOT / 'pro/app/src/test/python/test_overwrite_index.py'
                require(index_test.is_file(), 'Missing receipt index tests')
                subprocess.run([sys.executable, '-B', '-m', 'unittest', 'discover', '-s', str(index_test.parent)],
                               cwd=ROOT, check=True)
                outputs(matrix=json.dumps({'shard': SHARDS}))
            for stage in shards:
                build(candidate, stage, args.release)
    except (OSError, KeyError, ValueError, TypeError, ET.ParseError, subprocess.SubprocessError) as exc:
        result.update(passed=False, reason=safe(exc))
    emit(result, 'Refra Pro validation · ' + args.stage, None if args.dry_run else args.report_dir, 'validation-report')
    return 0 if result['passed'] else 1


if __name__ == '__main__':
    sys.exit(main())
