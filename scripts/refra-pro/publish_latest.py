#!/usr/bin/env python3
"""Manual release of previously tested and signature-verified Refra Pro assets.

The trusted caller owns signature verification and test gates. This step only
publishes immutable input bytes, never builds code, edits a branch or replaces
an asset. Run with GH_TOKEN and GITHUB_REPOSITORY in a serialized job.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from urllib.parse import quote
import zipfile

from common import api, require, sha

APK = 'Refra-Pro-arm64-v8a-NoML-release.apk'
SUMS = 'SHA256SUMS'
NOTES = 'CHANGELOG.md'
FILES = (APK, SUMS, NOTES)
TAG = re.compile(r'(?:0|[1-9][0-9]{0,8})(?:\.(?:0|[1-9][0-9]{0,8})){2}-pro\.[1-9][0-9]{0,2}')


def local_assets(folder):
    require(folder.is_dir() and not folder.is_symlink(), 'Expected an asset directory')
    result = {}
    for name in FILES:
        path = folder / name
        require(path.is_file() and not path.is_symlink(), f'Missing or unsafe file: {name}')
        size = path.stat().st_size
        require(0 < size < (2**31 if name == APK else 65536), f'Invalid file size: {name}')
        digest = hashlib.sha256()
        with path.open('rb') as source:
            for block in iter(lambda: source.read(1024 * 1024), b''):
                digest.update(block)
        result[name] = (size, digest.hexdigest())
    checked = set()
    for line in (folder / SUMS).read_text(encoding='ascii').splitlines():
        entry = re.fullmatch(r'([0-9a-fA-F]{64}) [ *](?:\./)?([^/]+)', line)
        require(entry, 'Malformed SHA256SUMS line')
        value, name = entry.groups()
        require(name in (APK, NOTES) and name not in checked, 'Unexpected or duplicate checksum entry')
        require(result[name][1] == value.lower(), f'Checksum mismatch: {name}')
        checked.add(name)
    require(APK in checked, 'Missing APK checksum')
    with zipfile.ZipFile(folder / APK) as archive:
        require({'AndroidManifest.xml', 'classes.dex'} <= set(archive.namelist()), 'Not an Android APK')
    notes = (folder / NOTES).read_text(encoding='utf-8').strip()
    require(notes and '\x00' not in notes, 'Empty or invalid changelog')
    return result, notes


def upload(repo, release_id, path):
    # Numeric id, fixed host and allowlisted name only. Avoid `gh release upload`
    # selecting a release by a non-unique draft tag, and never use --clobber.
    endpoint = f'https://uploads.github.com/repos/{repo}/releases/{release_id}/assets?name={path.name}'
    mime = 'application/vnd.android.package-archive' if path.name == APK else 'text/plain'
    proc = subprocess.run(['gh', 'api', '--method', 'POST', endpoint, '-H', 'Content-Type: ' + mime,
                           '--input', str(path.resolve(strict=True))], capture_output=True, timeout=1200)
    require(proc.returncode == 0, f'Upload failed: {path.name}; inspect draft and retry')


def tag_commit(root, tag):
    matches = api(f'{root}/git/matching-refs/tags/{tag}')
    require(isinstance(matches, list), 'Unexpected Git refs response')
    refs = [r['object'] for r in matches if r['ref'] == 'refs/tags/' + tag]
    if not refs:
        return None
    require(len(refs) == 1, 'Ambiguous release tag')
    obj = refs[0]
    for _ in range(8):
        if obj['type'] == 'commit':
            return sha(obj['sha'])
        require(obj['type'] == 'tag', 'Invalid tag target')
        obj = api(f"{root}/git/tags/{sha(obj['sha'])}")['object']
    raise ValueError('Excessively nested tag')


def releases(root, tag):
    # List with write credentials to include unpublished drafts, not only /tags/{tag}.
    found = []
    for page in range(1, 101):
        rows = api(f'{root}/releases?per_page=100&page={page}')
        require(isinstance(rows, list), 'Unexpected releases response')
        found.extend(row for row in rows if row['tag_name'] == tag)
        if len(rows) < 100:
            require(len(found) <= 1, 'Ambiguous release or draft')
            return found[0] if found else None
    raise ValueError('Cannot establish unique release')


def remote_assets(endpoint, local):
    rows = api(endpoint + '/assets?per_page=100')
    require(isinstance(rows, list), 'Unexpected release assets response')
    existing = set()
    for row in rows:
        name = row['name']
        require(name in local and name not in existing, 'Unexpected or duplicate remote asset')
        size, digest = local[name]
        require(row['state'] == 'uploaded' and row['size'] == size and row.get('digest') == 'sha256:' + digest,
                f'Unverified remote asset: {name}; refusing to overwrite')
        existing.add(name)
    return existing


def verify_download(repo, tag, expected):
    """Read the public APK without credentials. Never overwrite an existing release on failure."""
    url = f'https://github.com/{repo}/releases/download/{tag}/{APK}'
    with tempfile.TemporaryFile() as output:
        subprocess.run(['curl', '--fail', '--silent', '--show-error', '--location', '--proto', '=https',
                        '--retry', '4', '--retry-all-errors', '--max-time', '600', url],
                       stdout=output, timeout=1200, check=True)
        size = output.tell()
        output.seek(0)
        require((size, hashlib.file_digest(output, 'sha256').hexdigest()) == expected,
                'Public APK differs from verified bytes; inspect release manually')


def publish(repo, tag, commit, folder, dry_run=False, *, expected_head=None):
    expected_head = sha(expected_head or commit)
    require(re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9][A-Za-z0-9._-]*', repo), 'Invalid repository')
    require(TAG.fullmatch(tag), 'Expected major.minor.patch-pro.N')
    sha(commit)
    local, notes = local_assets(folder)
    root = 'repos/' + repo
    name = 'Refra Pro ' + tag
    body = notes + f'\n\n<!-- refra-pro-manual:{commit}:{local[APK][1]} -->'
    result = {'tag': tag, 'commit': commit, 'sha256': local[APK][1], 'dry_run': dry_run}
    branch = api(root)['default_branch']
    require(branch and isinstance(branch, str), 'Unknown default branch')

    def check_head():
        require(api(root)['default_branch'] == branch and
                api(root + '/branches/' + quote(branch, safe=''))['commit']['sha'] == expected_head,
                'Default branch moved; verify the candidate again')

    def check_draft(row):
        require(row['draft'] is True and row['prerelease'] is False and row['tag_name'] == tag and
                row['target_commitish'] == commit and row['name'] == name and
                row['body'].replace('\r\n', '\n') == body, 'Draft is not the matching Refra Pro release')

    release = releases(root, tag)
    target = tag_commit(root, tag)
    require(target is None or target == commit, 'Existing tag has another commit')
    if not release:
        require(target is None, 'Existing standalone tag; refusing to reuse')
        check_head()
        if dry_run:
            return dict(result, status='WOULD_CREATE_DRAFT', missing=list(FILES))
        release = api(root + '/releases', 'POST', {'tag_name': tag, 'target_commitish': commit,
                      'name': name, 'body': body, 'draft': True, 'prerelease': False})
    rid = release['id']
    require(type(rid) is int and rid > 0, 'Invalid release id')
    endpoint = f'{root}/releases/{rid}'
    if release['draft'] is False:
        require(target == commit and release['prerelease'] is False and release['tag_name'] == tag,
                'Cannot reuse existing release')
        require(remote_assets(endpoint, local) == set(FILES), 'Existing release has different assets')
        verify_download(repo, tag, local[APK])
        return dict(result, status='ALREADY_PUBLISHED', release_id=rid)

    check_draft(release)
    check_head()
    existing = remote_assets(endpoint, local)
    missing = [item for item in FILES if item not in existing]
    if dry_run:
        return dict(result, status='WOULD_RESUME', missing=missing, release_id=rid)
    for item in missing:
        upload(repo, rid, folder / item)
    check_draft(api(endpoint))
    require(remote_assets(endpoint, local) == set(FILES), 'Draft upload incomplete')
    # Never PATCH an existing release/tag to point it at another revision.
    require(tag_commit(root, tag) in (None, commit), 'Tag changed during upload')
    check_head()
    published = api(endpoint, 'PATCH', {'draft': False, 'make_latest': 'true'})
    require(published['id'] == rid and published['draft'] is False and published['prerelease'] is False and
            published['tag_name'] == tag and tag_commit(root, tag) == commit, 'Published version mismatch')
    require(api(root + '/releases/latest')['id'] == rid, 'GitHub did not mark release Latest')
    verify_download(repo, tag, local[APK])
    return dict(result, status='PUBLISHED_LATEST', release_id=rid)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--tag', required=True)
    parser.add_argument('--commit', required=True)
    parser.add_argument('--assets', required=True, type=Path)
    parser.add_argument('--dry-run', action='store_true')
    args = parser.parse_args()
    try:
        result = publish(os.environ.get('GITHUB_REPOSITORY', ''), args.tag, args.commit, args.assets, args.dry_run)
    except (OSError, ValueError, TypeError, KeyError, subprocess.SubprocessError, zipfile.BadZipFile) as exc:
        print(f'Publish blocked: {exc}', file=sys.stderr)
        return 1
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == '__main__':
    sys.exit(main())
