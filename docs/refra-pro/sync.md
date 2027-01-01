# Refra Pro 上游同步手册 · M6.1–M6.2

**只验证。** 此流程从受信任的默认分支发起，只写入 `upstream-sync/…`、草稿 PR 和 issue。不会更新默认分支或 `upstream-base.json`，不会签名、建 tag、发布、关闭 issue 或调用 AI。即使全部通过也只报告该候选 SHA 的验证结果。不要据此绕过 M4 的覆盖事务测试或真机验收。

## Actions 操作

1. 使用含完整 ReFra 祖先历史的仓库，默认分支须包含已审核的 Pro 脚本和基线。不要直接推送只含基线快照的浅克隆；先取得完整历史。开启 Issues，允许 GitHub Actions 创建 PR，允许机器人创建 `upstream-sync/*`；保护默认分支及工作流。使用 GitHub 托管的临时 x86-64 runner，禁止让候选代码运行在带私有凭据的持久机器上。
2. 在 **Actions → 同步上游 → Run workflow** 选择默认分支。首次可勾选 `dry_run`，只读 GitHub 最新稳定 release 和明确的 tag ref，解析带注释的 tag，不创建分支、PR 或 issue。`upstream_tag` 留空使用最新稳定 release，填写精确 tag 可以继续旧的冲突处理。除了自动提供的 `GITHUB_TOKEN`，无需任何 secret。
3. 默认不运行定时同步。只有仓库变量 `UPSTREAM_SYNC_SCHEDULE=true` 才会在每周一 04:23 UTC 运行；未开启时定时事件只产生跳过的任务。并发组串行，不中断进行中的任务。未发现新版时在 Summary 显示“已最新”。
4. 查看 Summary 和分片日志。必须核对报告中 `trusted_sha` 和 `tip`：只对当时的确切提交有效，后续提交须重新验证。本阶段不更新基线，因此下次对同一新版会复用分支，而不是假报已发布。

## 合并与人工恢复

```text
plan → sync（Git 对象合并）→ static → verify（测试 + 全变体）→ 结束
         │                   │         │
         └ 冲突 → 草稿 PR + issue       └ 任一失败 → issue
                             └ 阻断 → issue
```

`sync` 固定上游 tag 及其完整 commit，核对原始 LICENSE 摘要、祖先关系和版本提案；分支名为 `upstream-sync/<去掉 v 的版本>-<提交前12位>`。采用 `git merge-tree --write-tree` 和双父 `commit-tree`，不切换工作区、不执行候选脚本、不覆盖 index。文本冲突以带标记的 WIP 合并提交保留。JSON 和 Markdown 记录冲突文件、H1–H10 状态、上游变更统计和处理顺序；二进制、重命名和删除冲突未必有文本标记，务必根据冲突清单逐个核对两侧父提交。

人工处理时在独立克隆中 fetch，切换到报告中的同步分支，逐一解决后只暂存审核过的文件，提交并普通 push。**不要 squash/rebase 掉双父合并提交，不要改分支名或强推。** 再从默认分支点击 Run workflow。若其间上游又发布新版，输入原始 `upstream_tag`。脚本查询 origin 当前 tip，确认该 tip 包含指定的上游 commit，然后直接交给验证：不会再 merge、reset、push 或覆盖人工提交。仍是 WIP、仍有冲突标记、祖先不符、同一 tag 被移动或分支在读取时变化都会阻断。即使默认分支已前进，也只验证原 tip 对当前可信基线的差异，不会更新分支。

## 本地手动流程（同一套脚本）

准备 Git ≥ 2.38、Python ≥ 3.10、已登录的 gh CLI；完整构建另需 x86-64 Linux、JDK 21、上游配置的 Gradle daemon JBR 21、Android SDK 37.2、NDK 29.0.14206865、CMake 3.31.6、上游原生编译工具及足够的磁盘。运行在干净的可信默认分支仓库根目录，构建使用独立、无密钥、可丢弃的候选副本。不要把发布或 AI secrets 注入环境。

```bash
python3 -B -m unittest discover -s scripts/refra-pro/tests -v
python3 -B scripts/refra-pro/upstream_sync.py plan --dry-run
# 从上面 JSON 整体复制 tag 和完整 commit 执行：
python3 -B scripts/refra-pro/upstream_sync.py merge --tag "$TAG" --commit "$COMMIT" --dry-run
python3 -B scripts/refra-pro/upstream_sync.py merge --tag "$TAG" --commit "$COMMIT" --report-dir ../sync-report
# 上一条省略 --push 时只创建/复用本地分支；若需和 CI 一样创建/恢复 origin 分支，使用 --push。
# 退出码 2 = 冲突，3 = 阻断。只有 MERGED / RESUME 才进入下一步。
# TIP 取同步报告 tip；使用新的独立目录，不把报告写入候选仓库。
git clone --no-local --no-checkout . ../candidate
git -C ../candidate checkout --detach "$TIP"
python3 -B scripts/refra-pro/validate.py --base "$(git rev-parse HEAD)" --candidate ../candidate --tip "$TIP" --upstream "$COMMIT" --dry-run
python3 -B scripts/refra-pro/validate.py --base "$(git rev-parse HEAD)" --candidate ../candidate --tip "$TIP" --upstream "$COMMIT" --report-dir ../validation-report
```

本地使用 `--push` 恢复远端分支时，tip 可能只在 FETCH_HEAD：如独立候选克隆找不到该对象，从相同的 origin 显式 fetch 报告中的分支，再按 SHA checkout。`--dry-run` 不写分支、报告文件或 GitHub 数据，仅预览/只读检查，不表示全绿。`--stage static` 执行静态与脚本测试；`--stage tests` 执行 Android 主机测试；例如 `--stage online:Universal` 可复现单一编译分片。默认 `all` 运行全套，离线分片临时修改候选 `app.properties`，结束恢复。正常本地脚本测试只操作临时 Git 仓库和本地 bare origin，GitHub API 用 mock。

## 检查项、报告和权限

- `hook_manifest.json` 是 H1–H10 的主文件、标记、辅助锚点、保护路径和许可文件清单。代码中同一主文件的 BEGIN/END 必须成对且顺序正确。H5 核对队列和远端命中前复核，H6 核对两处开流、PUT 之前的快照检查、额外读流/上传路径。WebDAV 家族传输层、上传 worker、FreeUpSpace 变动一律升级人工。静态扫描是保守门槛，不是对任意新传输层的形式化证明。
- 比对可信 SHA 与候选 SHA 的依赖声明、构建脚本、锁文件、二进制依赖及许可/第三方清单；另查原始上游范围的许可变化，不能靠合并时丢弃上游许可证绕过。APK 模块仅允许预计的版本行变化。新的依赖或清单差异必须经人工核查传递依赖与许可，不能让候选修改可信规则自批。此版检查已入库声明和清单，不声称扫描了远端仓库动态变化的所有 POM。
- 单元测试和 10 个编译分片由 `validate.py` 枚举。在线、离线各 5 种 ABI，每种覆盖 NoML/WithML × Debug/Staging/Release/Gplay，共 80 个组合。强制 `-PrefraPro.unsigned=true`；缺少或跳过必测资格、保留策略、引擎和 FreeUpSpace 测试不通过。CI 仅恢复可信 Gradle 缓存，候选不回写；无对应缓存可冷启动。CI 不覆盖真实 MediaStore、系统权限、硬件编码和 OEM 行为。
- 默认权限为空；只有 `sync` 具备 `contents: write`，且仅运行可信 Git 操作。`static`、`verify` 以独立目录检出受信任脚本和固定候选 SHA，禁持久化凭据。只有 `conflict-report` 与 `failure-report` 有 `issues: write`，只有前者有 `pull-requests: write`。不将候选构建日志插入写权限脚本；报告只包含受限标识、检查摘要和运行链接。第三方 Action 固定完整 SHA。
- 冲突与失败按 `upstream-sync`、`upstream-tag:<版本>` 标签关联并更新机器人 issue，尚未查到 tag 的 API 故障归 `upstream-tag:unknown`。只有 M6.3 真正发布成功后才应由报告 job 关闭对应发布前 issue。本期不会关闭、合入或发布。

| 情况 | 处理 |
|---|---|
| 找不到稳定版本、tag 漂移、版本溢出或旧分支祖先不符 | 停止并报告，不改已有分支 |
| 合并冲突 | 保留 WIP 分支与报告、创建草稿 PR 和 issue，不构建 |
| 钩子文件改名、锚点缺失、门禁绕过、许可或 FreeUpSpace 变化 | 阻断并交人工核查，不运行候选构建 |
| 编译失败、超时、必测项缺失 | 关联 issue 与运行日志，保留候选分支 |
| GitHub 拒绝工作流文件改动或分支写入 | 不提升权限；保留诊断，必要时人工在独立克隆复现 |
| API 故障或仓库策略禁止机器人建 PR/issue | 以失败状态及现有 Summary 为准，恢复权限后重试，绝不因此判绿 |
