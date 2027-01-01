"""Trusted primitives used by both the command-line playbook and the CI jobs."""
from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MANIFEST = json.loads(Path(__file__).with_name('hook_manifest.json').read_text())
REPO = MANIFEST['upstream_repo']


def require(ok, message):
    if not ok:
        raise ValueError(message)


def sha(value):
    require(isinstance(value, str) and re.fullmatch(r'[0-9a-f]{40}', value), 'Expected a full Git object id')
    return value


def version(tag):
    component = r'(0|[1-9][0-9]{0,8})'
    match = re.fullmatch('v?' + r'\.'.join([component] * 3), tag)
    require(match, 'Not a stable major.minor.patch tag')
    return tuple(map(int, match.groups()))


def branch_name(tag, commit):
    version(tag)
    return f'upstream-sync/{tag.removeprefix("v")}-{sha(commit)[:12]}'


def git(repo, *args, codes=(0,), binary=False, index=None):
    # No shell, inherited git directory, client hooks, pager, external diff or replacement objects.
    env = {k: v for k, v in os.environ.items() if k not in {
        'GIT_DIR', 'GIT_WORK_TREE', 'GIT_INDEX_FILE', 'GIT_OBJECT_DIRECTORY', 'GIT_COMMON_DIR', 'GH_TOKEN'}}
    if index:
        env['GIT_INDEX_FILE'] = index
    p = subprocess.run(['git', '--no-replace-objects', '-c', 'core.hooksPath=/dev/null',
                        '-c', 'core.fsmonitor=false', '-c', 'commit.gpgSign=false', *args],
                       cwd=repo, capture_output=True, env=env, timeout=900)
    require(p.returncode in codes, f'git {args[0]} failed ({p.returncode}); check history, permissions and refs')
    return p.stdout if binary else p.stdout.decode('utf-8').rstrip('\n')


def replace_blob(repo, tree, path, data):
    """Build a new Git tree without checking out its files or running clean/smudge filters."""
    import tempfile
    tree = sha(tree)
    require(git(repo, 'ls-tree', tree, '--', path).startswith('100644 blob '), 'Expected a plain tracked file')
    with tempfile.TemporaryDirectory() as tmp:
        file = Path(tmp) / 'new-blob'
        file.write_bytes(data)
        blob = sha(git(repo, 'hash-object', '--no-filters', '-w', str(file)))
        # A private index avoids a potentially dirty real working copy.
        index = str(Path(tmp) / 'index')
        git(repo, 'read-tree', tree, index=index)
        git(repo, 'update-index', '--cacheinfo', '100644', blob, path, index=index)
        return sha(git(repo, 'write-tree', index=index))


def require_device_acceptance(repo, head, tip):
    accepted = sha(os.environ.get('REFRA_OVERWRITE_ACCEPTED_SHA', ''))
    require(git(repo, 'merge-base', accepted, sha(head)) == accepted, 'Device acceptance not in trusted history')
    require(git(repo, 'merge-base', head, sha(tip)) == head, 'Candidate no longer extends trusted history')
    paths = ['pro', *(h['file'] for h in MANIFEST['hooks'] if h['id'] not in {'H2', 'H10'})]
    require(not git(repo, 'diff', '--no-ext-diff', '--name-only', accepted, tip, '--', *paths),
            'Device-tested implementation changed; repeat device acceptance')
    test = 'pro/app/src/test/java/dev/refrapro/app/OverwriteTransactionTest.kt'
    require(git(repo, 'ls-tree', accepted, '--', test).startswith('100644 blob '),
            'Device acceptance must cover the overwrite implementation and tests')


def read_base(root):
    data = json.loads((root / 'upstream-base.json').read_text())
    require(data['upstream_repo'] == REPO, 'Untrusted upstream')
    sha(data['commit'])
    version(data['tag'])
    require(data['license_digest'] == hashlib.sha256((root / 'LICENSE').read_bytes()).hexdigest(),
            'Unapproved upstream license baseline')
    return data


def anchor_status(read, conflicts=()):
    status = {}
    for h in MANIFEST['hooks']:
        key, path = h['id'], h['file']
        if path in conflicts:
            status[key] = 'CONFLICTED'
            continue
        try:
            text = read(path)
        except FileNotFoundError:
            status[key] = 'MISSING'
            continue
        starts, ends = (list(re.finditer(rf'REFRA_PRO_HOOK_{side} {key}\b', text)) for side in ('BEGIN', 'END'))
        valid = (len(starts) == len(ends) == 1 and h['anchor'] in text[starts[0].end():ends[0].start()]
                 and all(anchor in text for anchor in h.get('additional_anchors', [])))
        status[key] = 'FOUND' if valid else 'ANCHOR_MOVED'
    return status


def api(endpoint, method='GET', payload=None):
    cmd = ['gh', 'api', '--method', method, endpoint]
    if payload is not None:
        cmd += ['--input', '-']
    p = subprocess.run(cmd, input=json.dumps(payload) if payload is not None else None,
                       text=True, capture_output=True, timeout=90)
    require(p.returncode == 0, f'GitHub {method} failed; check API access and repository settings')
    return json.loads(p.stdout)


def safe(text):
    # Only diagnostic identifiers and path statistics, not diffs, notes or build logs, cross jobs.
    return re.sub(r'[^A-Za-z0-9 ._/:,+=()\[\]-]', '?', str(text))[:400]


def outputs(**fields):
    if os.getenv('GITHUB_OUTPUT'):
        with open(os.environ['GITHUB_OUTPUT'], 'a') as out:
            for key, value in fields.items():
                require('\n' not in value and '\r' not in value and len(value) <= 30000, 'Invalid job output')
                print(f'{key}={value}', file=out)


def emit(data, title, directory=None, name='sync-report'):
    raw = json.dumps(data, ensure_ascii=True, indent=2)
    # Do not interpolate candidate strings into commands or Markdown.
    markdown = f'## {title}\n\n```json\n{raw.replace(chr(96), chr(63)).replace(chr(64), chr(63))[:50000]}\n```\n'
    if directory:
        directory.mkdir(parents=True, exist_ok=True)
        (directory / f'{name}.json').write_text(raw + '\n')
        (directory / f'{name}.md').write_text(markdown)
    if os.getenv('GITHUB_STEP_SUMMARY'):
        with open(os.environ['GITHUB_STEP_SUMMARY'], 'a') as out:
            print(markdown, file=out)
    print(raw)
    outputs(diagnostics=json.dumps(data, ensure_ascii=True, separators=(',', ':'))[:20000])
