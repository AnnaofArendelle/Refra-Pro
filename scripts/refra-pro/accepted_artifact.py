#!/usr/bin/env python3
"""Promote a specific signed candidate; never build, sign or select by latest run."""
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

from common import ROOT, api, git, read_base, require, require_device_acceptance, sha
from check_release_apk import verify_badging
from publish_latest import APK, FILES, local_assets, publish

REPO = 'AnnaofArendelle/Refra-Pro'
WORKFLOW = '.github/workflows/refra-pro-latest.yml'
NAME = 'Refra-Pro-verified-release'


def identify(repo, branch, run_id, artifact_id, commit):
    require(repo == REPO and branch == 'refra-pro', 'Unexpected fork or branch')
    require(all(re.fullmatch('[1-9][0-9]{0,18}', x) for x in (run_id, artifact_id)), 'Invalid run/artifact ID')
    root = f'repos/{repo}/actions'
    run = api(f'{root}/runs/{run_id}')
    require(run['id'] == int(run_id) and run['event'] == 'workflow_dispatch' and
            run['path'] == WORKFLOW and run['head_branch'] == branch and run['head_sha'] == sha(commit) and
            run['head_repository']['full_name'] == repo and run['repository']['full_name'] == repo and
            run['status'] == 'completed' and run['conclusion'] == 'success', 'Not a successful trusted candidate')
    jobs = api(f'{root}/runs/{run_id}/jobs?filter=latest&per_page=100')['jobs']
    for name, step in [('build / build', 'Test and assemble ARM64 NoML Release (unsigned)'),
                       ('sign', 'Sign and verify using the Refra Pro release certificate')]:
        matching = [j for j in jobs if j['name'] == name and j['conclusion'] == 'success']
        require(len(matching) == 1 and any(s['name'] == step and s['conclusion'] == 'success'
                                           for s in matching[0]['steps']), 'Missing build/sign evidence')
    require(not any(j['name'] == 'latest' and j['conclusion'] != 'skipped' for j in jobs),
            'A publish run is not a candidate')
    artifact = api(f'{root}/artifacts/{artifact_id}')
    source = artifact['workflow_run']
    require(artifact['id'] == int(artifact_id) and artifact['name'] == NAME and artifact['expired'] is False and
            source['id'] == int(run_id) and source['head_sha'] == commit and source['head_branch'] == branch and
            source['repository_id'] == source['head_repository_id'] == run['repository']['id'],
            'Artifact unavailable or from another run')
    require(re.fullmatch('sha256:[0-9a-f]{64}', artifact['digest']), 'Missing archive digest')
    return artifact['digest'][7:]


def extract(archive, digest, dest):
    with archive.open('rb') as source:
        require(hashlib.file_digest(source, 'sha256').hexdigest() == digest, 'Artifact archive digest mismatch')
    with zipfile.ZipFile(archive) as z:
        require(sorted(z.namelist()) == sorted(FILES), 'Unexpected or duplicate artifact members')
        for entry in z.infolist():
            require(0 < entry.file_size < (2**31 if entry.filename == APK else 65536), 'Invalid asset size')
        # Never interpret paths, attributes, or executable bits supplied in the archive.
        import shutil
        for name in FILES:
            with z.open(name) as src, (dest / name).open('xb') as out:
                shutil.copyfileobj(src, out)


def verify_signature(output, pin):
    pin = pin.replace(':', '').lower()
    certs = re.findall(r'certificate SHA-256 digest: ([a-f0-9]{64})$', output, re.M)
    require(re.fullmatch('[0-9a-f]{64}', pin) and certs == [pin] and 'Number of signers: 1' in output.splitlines(),
            'Unexpected release certificate')
    for scheme in (2, 3):
        require(any(line.startswith(f'Verified using v{scheme} scheme ') and line.endswith(': true')
                    for line in output.splitlines()), f'Missing v{scheme} signature')


def verify_assets(folder, digest, commit, base):
    files, notes = local_assets(folder)
    require(files[APK][1] == digest, 'Not the device-tested APK')
    require(f'- Source commit: `{commit}`' in notes.splitlines(), 'Candidate notes do not match the commit')
    tools = Path(os.environ['ANDROID_HOME']) / 'build-tools/37.0.0'
    apk = folder / APK
    subprocess.run([tools / 'zipalign', '-c', '-P', '16', '4', apk], check=True)
    badging = subprocess.check_output([tools / 'aapt2', 'dump', 'badging', apk], text=True)
    verify_badging(badging, base['refra_pro_tag'], base['refra_pro_version_code'] * 10 + 4)
    result = subprocess.check_output([tools / 'apksigner', 'verify', '--min-sdk-version', '24',
                                      '--verbose', '--print-certs', apk], text=True)
    verify_signature(result, os.environ['REFRA_CERT_SHA256'])


def main():
    env = os.environ
    repo, branch = env['GITHUB_REPOSITORY'], env['DEFAULT_BRANCH']
    require(env['GITHUB_REF'] == 'refs/heads/' + branch and env['GITHUB_EVENT_NAME'] == 'workflow_dispatch',
            'Use the trusted default branch')
    head = sha(env['GITHUB_SHA'])
    commit = sha(env['REFRA_OVERWRITE_ACCEPTED_SHA'])
    require(git(ROOT, 'rev-parse', 'HEAD') == head, 'Wrong checkout')
    require_device_acceptance(ROOT, head, head)
    # Allow workflow/documentation maintenance since acceptance, never a different app or build.
    paths = git(ROOT, 'diff', '--no-renames', '--name-only', '-z', commit, head, '--').split('\0')
    require(all(not p or p == 'README.md' or p.startswith(('docs/', '.github/workflows/', 'scripts/refra-pro/'))
                for p in paths), 'Build inputs changed: a new candidate and device test are required')
    run, artifact, digest = env['CANDIDATE_RUN'], env['CANDIDATE_ARTIFACT'], env['CANDIDATE_SHA256'].lower()
    require(re.fullmatch('[a-f0-9]{64}', digest), 'Invalid APK digest')
    preview = env['PREVIEW']
    require(preview in ('true', 'false'), 'Choose preview or publish')
    if preview == 'false':
        require(env.get('REFRA_ACCEPTED_APK') == f'{run}:{artifact}:{digest}', 'No matching device-tested artifact receipt')
    archive_digest = identify(repo, branch, run, artifact, commit)
    base = read_base(ROOT)
    with tempfile.TemporaryDirectory() as tmp:
        folder = Path(tmp)
        archive = folder / 'candidate.zip'
        with archive.open('xb') as out:
            subprocess.run(['gh', 'api', f'repos/{repo}/actions/artifacts/{artifact}/zip'], stdout=out,
                           check=True, timeout=900)
        extract(archive, archive_digest, folder)
        verify_assets(folder, digest, commit, base)
        print(f'Verified candidate {run} / {artifact} at {commit}: {digest}', flush=True)
        if preview == 'true':
            print('Read-only artifact verification. No tag or release modified.')
            return
        print(publish(repo, base['refra_pro_tag'], commit, folder, expected_head=head))


if __name__ == '__main__':
    main()
