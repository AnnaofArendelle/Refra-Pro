#!/usr/bin/env python3
"""Promote the exact verified commit. Never execute a candidate file in this process.

The workflow holds signed bytes in an immutable artifact before the first push.
A failed publish job can be rerun with the original receipt and artifact ID.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
from urllib.parse import quote

from common import ROOT, REPO, api, branch_name, git, outputs, read_base, replace_blob, require, sha, require_device_acceptance
from check_release_apk import verify_badging
from publish_latest import APK, SUMS, NOTES, publish, local_assets, tag_commit, releases
from upstream_sync import plan, proposal


def pinned(repo, head, tip, upstream, tag, default, *, resume=False):
    """Check fresh refs and the trusted baseline before signing and again before publishing."""
    head, tip, upstream = map(sha, (head, tip, upstream))
    branch = branch_name(tag, upstream)
    require(default and default != branch and default == git(ROOT, 'check-ref-format', '--branch', default), 'Bad branch')
    require(git(ROOT, 'rev-parse', 'HEAD') == head, 'Unpinned trusted checkout')
    require(git(ROOT, 'merge-base', head, tip) == head, 'Non-fast-forward candidate')
    require(git(ROOT, 'merge-base', upstream, tip) == upstream, 'Wrong upstream commit')
    require(not git(ROOT, 'log', '--format=%H', '--grep=^Refra Pro AI suggestion:', head + '..' + tip),
            'An AI branch is for review only, never automatic promotion')
    require_device_acceptance(ROOT, head, tip)
    base = read_base(ROOT)
    require(plan(base, tag)['commit'] == upstream, 'Upstream tag moved')
    require(api('repos/' + repo)['default_branch'] == default, 'Default branch changed')
    root = 'repos/' + repo + '/branches/'
    require(api(root + quote(branch, safe=''))['commit']['sha'] == tip, 'Sync branch changed')
    current = api(root + quote(default, safe=''))
    require(current.get('protected') is True, 'Enable protection on the default branch first')
    actual = sha(current['commit']['sha'])
    require(actual == head or (resume and actual == tip), 'Default branch moved')
    props = proposal(ROOT, tag, upstream, base, tip)
    return actual, dict(base, tag=tag, commit=upstream,
                        upstream_version_code=props['version_code_proposal'] // 1000,
                        refra_pro_tag=props['pro_tag_proposal'],
                        refra_pro_version_code=props['version_code_proposal'])


def advance(repo, branch, previous, target):
    """An explicit old SHA as a compare-and-swap *plus* a mandatory FF check, never a rewrite."""
    ref = 'refs/heads/' + branch
    require(git(repo, 'merge-base', sha(previous), sha(target)) == previous, 'Refusing history rewrite')
    if previous != target:
        git(repo, 'push', '--atomic', '--no-follow-tags', '--force-with-lease=' + ref + ':' + previous,
            'origin', target + ':' + ref)


def check_apk(apk, record):
    require(apk.is_file() and not apk.is_symlink(), 'No regular APK')
    tools = Path(os.environ['ANDROID_HOME']) / 'build-tools/37.0.0'
    subprocess.run([str(tools / 'zipalign'), '-c', '-P', '16', '4', apk], check=True)
    report = subprocess.check_output([str(tools / 'aapt2'), 'dump', 'badging', apk], text=True)
    verify_badging(report, record['refra_pro_tag'], record['refra_pro_version_code'] * 10 + 4)


def changelog(repo, tip, base, record, folder):
    release = api(f"repos/{REPO}/releases/tags/{record['tag']}")
    require(release['tag_name'] == record['tag'] and not release['draft'] and not release['prerelease'],
            'Upstream release changed')
    # Body is data: quoted text, bounded size, no mentions, HTML, inline images or fenced code.
    notes = ''.join(c if c.isprintable() or c == '\n' else ' ' for c in (release.get('body') or '')[:5000])
    notes = '\n'.join('    ' + line for line in notes.replace('@', '＠').replace('`', "'").splitlines())
    apk = folder / APK
    check_apk(apk, record)
    with apk.open('rb') as stream:
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    previous_tag = base['refra_pro_tag']
    require(re.fullmatch(r'\d+\.\d+\.\d+-pro\.\d+', previous_tag), 'Invalid previous release')
    previous = releases('repos/' + repo, previous_tag)
    previous_url = (f'https://github.com/{repo}/releases/tag/{previous_tag}' if previous and not previous['draft']
                    else f'https://github.com/{repo}/releases')
    text = f'''# Refra Pro {record['refra_pro_tag']}

Independent fork · Commit `{tip}` · Upstream [{record['tag']}](https://github.com/{REPO}/releases/tag/{record['tag']}) (`{record['commit']}`)

- Signed ARM64 NoML APK: `{APK}` · SHA-256 `{digest}`
- Passed: H1–H10, WebDAV gates, unchanged FreeUpSpace, dependency/license review, script and host tests including overwrite recovery, 80 online/offline builds, APK identity and pinned certificate.
- CI cannot replace physical-device MediaStore, codec and permission checks. Back up originals first.
- [Prior releases]({previous_url}): finish any pending recovery and back up data before rollback. Android may require uninstall to downgrade; uninstall removes private recovery files. Never uninstall during recovery.

## Upstream notes

{notes}
'''
    (folder / NOTES).write_text(text, encoding='utf-8')
    (folder / SUMS).write_text(f'{digest}  {APK}\n{hashlib.sha256(text.encode()).hexdigest()}  {NOTES}\n')
    local_assets(folder)
    outputs(signed_sha256=digest)


def promote(repo, default, current, tip, record, folder, dry_run):
    root = 'repos/' + repo
    pro = record['refra_pro_tag']
    local, _ = local_assets(folder)
    require(local[APK][1] == os.environ['SIGNED_SHA256'], 'Artifact differs from verified bytes')
    release = releases(root, pro)
    tag = tag_commit(root, pro)
    require((not tag and not release) or (current == tip and release and tag in (None, tip)),
            'Inspect pre-existing release state before promotion')
    if dry_run:
        return 'WOULD_PROMOTE'
    advance(ROOT, default, current, tip)
    result = publish(repo, pro, tip, folder)
    require(result['status'] in ('PUBLISHED_LATEST', 'ALREADY_PUBLISHED'), 'Publication incomplete')
    require(api(root + '/releases/latest')['id'] == result['release_id'], 'Latest mismatch')
    require(tag_commit(root, pro) == tip, 'Release ref moved')
    outputs(published=pro)
    # Only after publication. This commit changes the baseline file and nothing else.
    tree = replace_blob(ROOT, git(ROOT, 'rev-parse', tip + '^{tree}'), 'upstream-base.json',
                        (json.dumps(record, indent=2) + '\n').encode())
    baseline = sha(git(ROOT, 'commit-tree', tree, '-p', tip, '-m', f'Record published upstream {pro}'))
    require(git(ROOT, 'diff', '--name-only', tip, baseline) == 'upstream-base.json', 'Unexpected baseline patch')
    advance(ROOT, default, tip, baseline)
    return result['status']


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['guard', 'stage', 'promote'])
    parser.add_argument('--dry-run', action='store_true')
    args = parser.parse_args()
    env = os.environ
    repo, default, tip = env['GITHUB_REPOSITORY'], env['DEFAULT_BRANCH'], sha(env['TIP'])
    require(repo == 'AnnaofArendelle/Refra-Pro' and env['GITHUB_REF'] == 'refs/heads/' + default,
            'Only the trusted fork default branch can promote')
    require(env.get('UPSTREAM_AUTO_RELEASE') == 'true', 'Automatic publishing disabled')
    current, record = pinned(repo, env['GITHUB_SHA'], tip, env['UPSTREAM'], env['SYNC_TAG'], default,
                             resume=args.action == 'promote')
    if args.action == 'guard':
        check_apk(Path('incoming/unsigned.apk'), record)
    elif args.action == 'stage':
        if not args.dry_run:
            changelog(repo, tip, read_base(ROOT), record, Path('dist'))
    else:
        print(promote(repo, default, current, tip, record, Path('dist'), args.dry_run))


if __name__ == '__main__':
    main()
