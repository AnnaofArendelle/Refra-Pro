#!/usr/bin/env python3
"""Verify the selected package against the audited Refra Pro version record."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess


def verify_badging(text, tag, code):
    match = re.search(r"^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'", text, re.M)
    if (not match or match.groups() != ('app.refrapro', str(code), tag)
            or "native-code: 'arm64-v8a'" not in text.splitlines()
            or re.search(r'^application-debuggable(?:\s|$)', text, re.M)):
        raise ValueError('Unexpected APK package, release version, ABI or debug flag')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path)
    parser.add_argument('--changelog', type=Path)
    args = parser.parse_args()
    base = json.loads(Path('upstream-base.json').read_text())
    tag = base['refra_pro_tag']
    if not re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+-pro\.[1-9][0-9]*', tag):
        raise ValueError('Unexpected version format')
    code = base['refra_pro_version_code'] * 10 + 4
    aapt = Path(os.environ['ANDROID_HOME']) / 'build-tools/37.0.0/aapt2'
    report = subprocess.check_output([str(aapt), 'dump', 'badging', str(args.apk.resolve())], text=True)
    verify_badging(report, tag, code)
    if args.changelog:
        commit = os.environ['GITHUB_SHA']
        if not re.fullmatch(r'[a-f0-9]{40}', commit):
            raise ValueError('Unexpected source commit format')
        args.changelog.write_text(f'''# Refra Pro {tag}

Unofficial fork · [ReFra upstream release {base['tag']}](https://github.com/IacobIonut01/ReFra/releases/tag/{base['tag']})

- Source commit: `{commit}`
- Signed Android release: `app.refrapro`, ARM64 NoML, version code `{code}`.
- Includes local image/video compression and WebDAV eligibility controls (opt-in).
- Required checks: hook and WebDAV static checks, unchanged FreeUpSpace/download logic, engine, eligibility, copy and overwrite transaction tests, APK alignment, package and signing certificate verification.
- Before updating, finish pending batches and back up important originals. Android may require uninstalling before installing an earlier version; uninstalling deletes app data. Keep prior APKs and checksums.
- Automated tests do not replace validation on your Android device and your WebDAV server.
''', encoding='utf-8')
    print(f'Verified app.refrapro {tag} ({code}), ARM64 NoML release')


if __name__ == '__main__':
    main()
