#!/usr/bin/env python3
"""Plan and prepare a validation-only sync, without ever checking out candidate code."""
from __future__ import annotations

import argparse
import hashlib
import re
import sys
from pathlib import Path

from common import (ROOT, REPO, MANIFEST, anchor_status, api, branch_name, emit, git,
                    outputs, read_base, require, safe, sha, version, replace_blob)

UPSTREAM = f'https://github.com/{REPO}.git'


def plan(base, requested=''):
    if requested:
        version(requested)
    release = api(f'repos/{REPO}/releases/' + ('tags/' + requested if requested else 'latest'))
    tag = release['tag_name']
    target = version(tag)
    require(not release['draft'] and not release['prerelease'] and (not requested or tag == requested),
            'Not a published stable release')
    outputs(tag=tag)
    # Resolve the tag ref, never a same-named branch. Peel annotated tags explicitly.
    obj = api(f'repos/{REPO}/git/ref/tags/{tag}')['object']
    for _ in range(8):
        if obj['type'] != 'tag':
            break
        obj = api(f"repos/{REPO}/git/tags/{sha(obj['sha'])}")['object']
    require(obj['type'] == 'commit', 'Upstream tag does not identify a commit')
    commit = sha(obj['sha'])
    previous = version(base['tag'])
    require(target >= previous, 'Release older than upstream-base')
    require(target != previous or commit == base['commit'], 'Upstream tag moved')
    return {'status': 'UP_TO_DATE' if target == previous else 'SYNC_NEEDED',
            'tag': tag, 'commit': commit, 'branch': branch_name(tag, commit)}


def proposal(repo, tag, commit, base, existing_tip=None):
    text = git(repo, 'show', f'{commit}:app/androidApp/build.gradle.kts')
    codes = re.findall(r'(?m)^\s*versionCode\s*=\s*([0-9]+)\s*$', text)
    require(len(codes) == 1, 'Cannot determine upstream versionCode')
    code = int(codes[0]) * 1000 + 1
    require(base['refra_pro_version_code'] < code and code * 10 + 4 <= 2100000000,
            'versionCode would go backwards or overflow after ABI offset')
    name = tag.removeprefix('v') + '-pro.1'
    if git(repo, 'tag', '--list', name):
        require(existing_tip and git(repo, 'rev-parse', 'refs/tags/' + name + '^{commit}') == existing_tip,
                'Pro tag already exists; inspect release state')
    return {'pro_tag_proposal': name, 'version_code_proposal': code}


def adapt_version(repo, base, head, commit, tree, paths, result):
    """Resolve ONLY the mechanical version conflict, never another build-script edit."""
    path = 'app/androidApp/build.gradle.kts'
    before, after, trusted = (git(repo, 'show', f'{ref}:{path}', binary=True).decode()
                              for ref in (base['commit'], commit, head))
    if 'REFRA_PRO_HOOK_BEGIN H2' not in trusted:
        return tree, paths
    pattern = r'(?m)^( +versionCode = )[0-9]+$|^( +versionName = )"[0-9.]+"$'
    old, old_count = re.subn(pattern, 'VERSION', before)
    new, new_count = re.subn(pattern, 'VERSION', after)
    if old != new or (old_count, new_count) != (2, 2):
        return tree, paths  # retain conflict for a human
    previous = (f'        versionCode = {base["refra_pro_version_code"]}\n'
                f'        versionName = refraProVersionName ?: "{base["refra_pro_tag"]}"')
    next_version = (f'        versionCode = {result["version_code_proposal"]}\n'
                    f'        versionName = refraProVersionName ?: "{result["pro_tag_proposal"]}"')
    require(trusted.count(previous) == 1, 'Reconcile H2 version with upstream-base')
    # Do not erase chmod or symlink conflicts under a version-only change.
    for rev in (head, base['commit'], commit):
        require(git(repo, 'ls-tree', rev, '--', path).startswith('100644 blob '), 'H2 file mode changed')
    updated = replace_blob(repo, tree, path, trusted.replace(previous, next_version).encode())
    return updated, [p for p in paths if p != path]


def conflicts(repo, base, tag, commit, branch, tree, files):
    def read(path):
        if not git(repo, 'ls-tree', tree, '--', path):
            raise FileNotFoundError(path)
        return git(repo, 'show', f'{tree}:{path}')

    hooks = anchor_status(read, files)
    affected = [key for key, state in hooks.items() if state != 'FOUND']
    summaries = {}
    for hook in MANIFEST['hooks']:
        change = git(repo, 'diff', '--no-ext-diff', '--shortstat', base['commit'], commit, '--', hook['file'])
        if change:
            summaries[hook['id']] = safe(change.strip())
    order = ['H5', 'H6', 'H8', 'H1', 'H2', 'H10', 'H9', 'H3', 'H4', 'H7']
    return {'status': 'CONFLICT', 'base_tag': base['tag'], 'base_commit': base['commit'],
            'tag': tag, 'commit': commit, 'branch': branch, 'hook_status': hooks,
            'affected_hooks': affected, 'conflicted_files': [safe(path) for path in files],
            'upstream_diff': summaries, 'suggested_order': [h for h in order if h in affected] + ['other files', 'validate']}


def prepare(repo, base, tag, commit, *, push=False, dry_run=False, upstream=UPSTREAM):
    """Use a fresh full clone at the trusted SHA. Never stage, switch or reset the worktree."""
    branch = branch_name(tag, commit)
    require(version(tag) > version(base['tag']), 'Target must be newer than upstream-base')
    head = sha(git(repo, 'rev-parse', 'HEAD'))
    require(git(repo, 'merge-base', base['commit'], head) == base['commit'], 'Base not in trusted history')
    require(hashlib.sha256(git(repo, 'show', base['commit'] + ':LICENSE', binary=True)).hexdigest()
            == base['license_digest'], 'Baseline license digest mismatch')
    ref = 'refs/heads/' + branch
    pattern = ref.rsplit('-', 1)[0] + '-*'
    refs = (git(repo, 'ls-remote', '--heads', 'origin', pattern) if push else
            git(repo, 'for-each-ref', '--format=%(objectname)%09%(refname)', pattern))
    existing = dict(line.split('\t')[::-1] for line in refs.splitlines())
    require(not existing or set(existing) == {ref}, 'Different commit for this tag; refusing to create another branch')
    result = {'branch': branch, 'tag': tag, 'commit': commit, 'trusted_sha': head}
    if dry_run:
        return dict(result, status='WOULD_RESUME' if existing else 'WOULD_MERGE')
    # Fetch into FETCH_HEAD only. No local tags, tracking-branch checkout or candidate scripts.
    git(repo, 'fetch', '--no-tags', '--no-recurse-submodules', upstream, f'refs/tags/{tag}')
    require(git(repo, 'rev-parse', 'FETCH_HEAD^{commit}') == commit, 'Tag moved after discovery')
    require(git(repo, 'merge-base', base['commit'], commit) == base['commit'], 'Upstream ancestry changed')
    result.update(proposal(repo, tag, commit, base, existing.get(ref)))
    if existing:
        tip = sha(existing[ref])
        if push:
            git(repo, 'fetch', '--no-tags', '--no-recurse-submodules', 'origin', ref)
            require(git(repo, 'rev-parse', 'FETCH_HEAD') == tip, 'Sync branch moved during discovery; retry')
        require(git(repo, 'merge-base', commit, tip) == commit, 'Existing sync branch lacks the requested upstream commit')
        # Never push, merge or switch on resume. Validate the pinned **remote** tip, not HEAD.
        return dict(result, status='RESUME', tip=tip)

    require(git(repo, 'merge-base', commit, head) != commit, 'Upstream already integrated; check upstream-base')
    raw = git(repo, 'merge-tree', '--write-tree', '--name-only', '--no-messages', '-z', head, commit, codes=(0, 1))
    tree, *paths = raw.rstrip('\0').split('\0')
    sha(tree)
    tree, paths = adapt_version(repo, base, head, commit, tree, paths, result)
    message = f'Merge ReFra {tag} for validation'
    if paths:
        result.update(conflicts(repo, base, tag, commit, branch, tree, paths))
        message = 'WIP: unresolved Refra Pro sync ' + tag
    else:
        result['status'] = 'MERGED'
    tip = sha(git(repo, 'commit-tree', tree, '-p', head, '-p', commit, '-m', message))
    result['tip'] = tip
    if push:
        # A regular push only. If GitHub denies workflow file edits, never request workflow privileges.
        try:
            git(repo, 'push', '--no-follow-tags', 'origin', f'{tip}:{ref}')
        except ValueError:
            result.update(status='BLOCKED', reason='Cannot push sync branch; check branch rules or workflow changes')
    else:
        git(repo, 'update-ref', ref, tip, '0' * 40)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=['plan', 'merge'])
    parser.add_argument('--tag', default='')
    parser.add_argument('--commit')
    parser.add_argument('--dry-run', action='store_true')
    parser.add_argument('--push', action='store_true')
    parser.add_argument('--report-dir', type=Path)
    args = parser.parse_args()
    try:
        base = read_base(ROOT)
        if args.command == 'plan':
            data = plan(base, args.tag)
        else:
            data = prepare(ROOT, base, args.tag, args.commit, push=args.push, dry_run=args.dry_run)
    except (ValueError, KeyError, OSError, TypeError, RuntimeError) as exc:
        data = {'status': 'BLOCKED', 'reason': safe(exc)}
    status = data['status']
    outputs(**{k: data[k] for k in ('status', 'branch', 'commit', 'tip') if k in data})
    emit(data, '已最新' if status == 'UP_TO_DATE' else 'Refra Pro · ' + status,
         None if args.dry_run else args.report_dir)
    return {'CONFLICT': 2, 'BLOCKED': 3}.get(status, 0)


if __name__ == '__main__':
    sys.exit(main())
