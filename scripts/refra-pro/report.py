#!/usr/bin/env python3
"""Idempotent tag-scoped escalation. Only the two reporting jobs may use this writer."""
from __future__ import annotations

import argparse
import json
import os
import re
from urllib.parse import urlencode

from common import api, branch_name, require, safe, version


def issue_label(tag):
    if tag == 'unknown':
        return 'upstream-tag:unknown'
    version(tag)
    return 'upstream-tag:' + tag.removeprefix('v')


def pages(path, **filters):
    for i in range(1, 101):
        entries = api(path + '?' + urlencode(dict(filters, per_page=100, page=i)))
        yield from entries
        if len(entries) < 100:
            return
    raise ValueError('Too many results; refusing to create duplicate reports')


def issue(prefix, tag, body):
    labels = ['upstream-sync', issue_label(tag)]
    available = {item['name'] for item in pages(prefix + '/labels')}
    for label in labels:
        if label not in available:
            api(prefix + '/labels', 'POST', {'name': label, 'color': 'bb4d00'})
    path = prefix + '/issues'
    title = '[upstream-sync] ' + tag + ' · 需要人工处理'
    for item in pages(path, state='open', labels=','.join(labels)):
        if ('pull_request' not in item and item['title'] == title and
                item['user']['login'] == 'github-actions[bot]'):
            return api(path + '/' + str(int(item['number'])), 'PATCH', {'body': body})
    return api(path, 'POST', {'title': title, 'body': body, 'labels': labels})


def draft(prefix, repo, branch, base, tag, body):
    path = prefix + '/pulls'
    for pr in pages(path, state='open', head=repo.split('/')[0] + ':' + branch, base=base):
        if pr['head']['repo']['full_name'] == repo and pr['head']['ref'] == branch:
            require(pr['draft'], 'Existing sync PR is not a draft; inspect manually')
            return pr
    return api(path, 'POST', {'title': '[WIP] ReFra ' + tag + ' · 解决上游冲突', 'body': body,
                              'head': branch, 'base': base, 'draft': True})


def report(kind, dry_run=False):
    repo, run = os.environ['GITHUB_REPOSITORY'], os.environ['GITHUB_RUN_ID']
    require(re.fullmatch(r'[\w.-]+/[\w.-]+', repo) and run.isdigit(), 'Invalid workflow identity')
    tag = os.getenv('SYNC_TAG') or 'unknown'
    issue_label(tag)
    branch = os.getenv('SYNC_BRANCH', '')
    if branch or kind == 'conflict':
        require(branch == branch_name(tag, os.environ['SYNC_COMMIT']), 'Invalid branch')
    url = f'https://github.com/{repo}/actions/runs/{run}'
    text = [f'**{kind}** · ReFra `{tag}` · [检查运行及日志]({url})', '',
            '本轮只验证，不合入、不签名、不发布。',
            '如有冲突，请处理所有冲突（包括二进制、删除/改名），提交并推送原同步分支，再从默认分支运行“同步上游”。',
            '复现：见 `docs/refra-pro/sync.md`。', '']
    if branch:
        text.append(f'分支：`{branch}`')
    # Never render arbitrary candidate logs, links, mentions, HTML or strings as commands.
    for name in ('STAGES', 'PLAN_REPORT', 'SYNC_REPORT', 'CHECK_REPORT'):
        value = os.getenv(name)
        if value:
            try:
                rows = json.dumps(json.loads(value), indent=2, ensure_ascii=True).splitlines()
            except ValueError:
                rows = ['Long report; read the job summary.']
            text += ['', name, '```text', '\n'.join(map(safe, rows))[:12000], '```']
    body = '\n'.join(text)
    if dry_run:
        print(body)
        return
    prefix = 'repos/' + repo
    for_pr = kind == 'conflict'
    # Create the issue even if repository settings subsequently reject draft PR creation.
    record = issue(prefix, tag, body)
    if for_pr:
        draft(prefix, repo, branch, os.environ['DEFAULT_BRANCH'], tag,
              body + '\n\n跟踪：#' + str(int(record['number'])))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('kind', choices=('conflict', 'failure'))
    parser.add_argument('--dry-run', action='store_true')
    args = parser.parse_args()
    report(args.kind, args.dry_run)
