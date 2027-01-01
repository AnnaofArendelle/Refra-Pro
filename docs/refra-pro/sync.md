# Refra Pro 上游同步与升级验收手册

**默认只验证。** `UPSTREAM_AUTO_RELEASE` 留空或为 `false` 时，流程从受信任的默认分支发起，只写入 `upstream-sync/…`、草稿 PR 和 issue。即使全部通过，也不自动合入、签名、发布或更新基线。显式启用自动发布的前置条件、恢复方案及 AI 边界见文末；本手册不证明仓库已启用相关开关或跑过新版本同步。

## Actions 操作

1. 使用含完整 ReFra 祖先历史的仓库，默认分支须包含已审核的 Pro 脚本和基线。不要直接推送只含基线快照的浅克隆；先取得完整历史。开启 Issues，允许 GitHub Actions 创建 PR，允许机器人创建 `upstream-sync/*`；保护默认分支及工作流。使用 GitHub 托管的临时 x86-64 runner，禁止让候选代码运行在带私有凭据的持久机器上。
2. 在 **Actions → 同步上游 → Run workflow** 选择默认分支。首次可勾选 `dry_run`，只读 GitHub 最新稳定 release 和明确的 tag ref，解析带注释的 tag，不创建分支、PR 或 issue。`upstream_tag` 留空使用最新稳定 release，填写精确 tag 可以继续旧的冲突处理。在默认只验证模式下，除了自动提供的 `GITHUB_TOKEN`，无需任何 secret。
3. 默认不运行定时同步。只有仓库变量 `UPSTREAM_SYNC_SCHEDULE=true` 才会在每周一 04:23 UTC 运行；未开启时定时事件只产生跳过的任务。并发组串行，不中断进行中的任务。未发现新版时在 Summary 显示“已最新”。
4. 查看 Summary 和分片日志。必须核对报告中 `trusted_sha` 和 `tip`：只对当时的确切提交有效，后续提交须重新验证。仅验证模式不更新基线，因此下次对同一新版会复用分支，而不是假报已发布。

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
- 默认权限为空。`sync` 以 `contents: write` 运行可信 Git 操作，仅推送同步分支。`static`、`verify` 在独立目录检出可信脚本和固定候选 SHA，不持久化凭据。自动发布涉及的 `sign` 只读，`promote` 才获得正式晋级的 `contents: write`。只有 `conflict-report` 与 `failure-report` 有 `issues: write`，只有前者有冲突草稿 PR 的写权限。报告只包含受限标识、检查摘要和运行链接，不将候选构建日志插入写权限脚本。第三方 Action 固定完整 SHA。
- 冲突与失败按 `upstream-sync`、`upstream-tag:<版本>` 标签关联并更新机器人 issue，尚未查到 tag 的故障归 `upstream-tag:unknown`。仅验证不能关闭 issue。自动发布成功后的状态报告仅关闭匹配该 tag 的机器人 issue，并附上 Release 链接，不碰其他 tag、手工 issue 或 PR。

| 情况 | 处理 |
|---|---|
| 找不到稳定版本、tag 漂移、版本溢出或旧分支祖先不符 | 停止并报告，不改已有分支 |
| 合并冲突 | 保留 WIP 分支与报告、创建草稿 PR 和 issue，不构建 |
| 钩子文件改名、锚点缺失、门禁绕过、许可或 FreeUpSpace 变化 | 阻断并交人工核查，不运行候选构建 |
| 编译失败、超时、必测项缺失 | 关联 issue 与运行日志，保留候选分支 |
| GitHub 拒绝工作流文件改动或分支写入 | 不提升权限；保留诊断，必要时人工在独立克隆复现 |
| API 故障或仓库策略禁止机器人建 PR/issue | 以失败状态及现有 Summary 为准，恢复权限后重试，绝不因此判绿 |

## 升级验收矩阵（默认均未测）

先在本地隔离 Git 仓库和模拟 API 上跑回归。涉及真实 push、Issue 或签名的操作必须获得仓库维护者许可，不用生产分支制造故障。验收时保存目标 tag 和完整 SHA、每次运行 ID、每一分片的报告及操作前后 refs。

```bash
python3 -B -m unittest discover -s scripts/refra-pro/tests -p 'test_upstream_sync.py' -v
python3 -B -m unittest discover -s scripts/refra-pro/tests -p 'test_validate.py' -v
# 以下为只读复核。需已按前文准备 candidate、TIP 和 COMMIT；必须在可信分支执行。
git -C ../candidate merge-base --is-ancestor "$COMMIT" "$TIP"
git -C ../candidate diff --exit-code "$(git rev-parse HEAD)" "$TIP" -- 'app/**/FreeUpSpace*.kt' 'app/**/CloudDownload*.kt'
python3 -B scripts/refra-pro/validate.py --candidate ../candidate --base "$(git rev-parse HEAD)" --tip "$TIP" --upstream "$COMMIT" --release --dry-run
```

| ID | 操作 | 验收证据和阻断条件 |
|---|---|---|
| U1 | 固定基线、无新版、带注释 tag、同名 tag 指向不同 SHA、版本回退各跑一次 | 无新版不建分支，同名漂移或旧版本阻断；`dry_run` 前后 refs 和 issue 不变。 |
| U2 | 制造文本与重命名冲突；检查 `git show -s --format='%P' "$TIP"`，检查 WIP 树及报告 | 双父提交的第二父为目标上游，文本标记保留；报告列出文件、锚点、上游变更和顺序。只开一个对应草稿与 issue，不走发布。 |
| U3 | 人工解决后 push，记录分支新 SHA；指定原 tag 再次 dispatch | `RESUME` 的 `tip` 等于人工 SHA；无新 merge、无强推。验证确实读取该 tip，若仍有标记或触及保护文件，继续失败。 |
| U4 | 在隔离样本中分别改名 H6、移动锚点、增加直接开流、修改 FreeUpSpace、改 LICENSE、改依赖清单 | 逐项失败，不打 tag、不合入。仅机械版本行变更可自动适配；其他 Gradle 改动须人工复核。 |
| U5 | 运行完整矩阵；在模拟结果中去掉一个必测类、跳过一例、令任一编译分片超时 | 只要一处缺失、失败或超时，签名和发布不可运行。枚举任务、`--dry-run` 或仅跑 ARM64 不等于实跑全绿。 |
| U6 | 验证完成后模拟默认分支、同步分支或上游 tag 发生移动；拒绝推送、签名无效或成品被改写 | 停止，保留证据。不能强推覆盖新提交或自动重选另一个 SHA。 |
| U7 | 模拟快进后发布 API 超时、公开后写基线失败、关单时 API 失败 | 按下表逐步恢复。核实只有对应 tag 的机器人 issue 被关闭；旧 Release、其他 tag、人工 issue 均不改。 |

## 显式自动发布与中断恢复

仅限已审查的非官方 Fork `AnnaofArendelle/Refra-Pro`。只有已具备 `sign` / `promote` 作业的版本、受保护的默认分支、允许工作流进行受限快进、四个签名 Secrets、独立证书指纹和 [真机验收绑定](release.md) 等条件全部满足，才可由维护者考虑将 `UPSTREAM_AUTO_RELEASE` 设为 `true`。不允许为了自动推送而拆除分支保护。若未实现任何一项门槛，**保持变量关闭**。`UPSTREAM_SYNC_SCHEDULE` 独立控制定时触发；不要同时开启两个开关，除非已经批准无人值守发布。`--release` 是验证/暂存选项，本身不执行公开发布。

正常顺序：固定 SHA → 静态、全部 80 项构建和主机测试（含 M4 恢复）→ 只取在线 ARM64 NoML Release → 独立验签 → 快进已验证的候选提交 → 公开 Release 并核对 Latest → 单独提交仅更新 `upstream-base.json` → 状态报告。Git 与 GitHub API 不是同一个原子事务，出现异常时先关定时触发，核实实际 refs、Release 和资产，不能假定失败等于“什么都没发生”。

| 最后可证明的状态 | 恢复操作 |
|---|---|
| 未快进 | 修复原因后重新验证；不能把原签名产物套给新 SHA。 |
| 已快进、未公开 | 保留原运行的签名 artifact ID、哈希和分支。只重跑原运行的失败 jobs；草稿已有同名资产不一致或签名产物已过期时停止，人工处置，不覆盖。 |
| 已公开、基线仍旧 | 核验实际 Latest、tag 解引用和三个资产，再重跑原失败作业，避免重复发布。基线提交应只改 `upstream-base.json`；跟踪 `post-release` issue 至完成。 |
| 基线已经更新，通知失败 | 只重跑报告作业或人工核对后补报告、关单。若远端已接受 push 但本地未收到确认，先对比基线与父提交，不能再推送一份伪造的基线。 |

任何时点如原 tag、候选 SHA、默认分支或签名资产与原运行证据不符，转人工，禁止自动回滚公共分支。设备回退参见 [发布手册](release.md)。

## 可选 AI 冲突建议

只在待验版本提供 `refra-pro-ai.yml` 且经过数据出境审查时才可使用。默认关闭。先确认外部服务可接收有限的公开冲突源码，禁止发送私密差异、用户媒体、签名密钥或 GitHub 凭据。在已获批准的仓库配置 `AI_CONFLICT_ASSIST=true`、无查询参数的 HTTPS `REFRA_AI_ENDPOINT`、`REFRA_AI_MODEL` 和独立 Secret `REFRA_AI_TOKEN`。从默认分支手动填写 `upstream_tag` 和原始冲突 WIP 的完整 `sync_tip`。

验收：关闭或缺失配置不得调用服务；分支移动则拒绝；建议只能生成独立 `ai-suggestion/…` 草稿 PR 并运行无秘密验证。无论检查结果如何，不能自动合入、签名或发布；由人逐文件审阅并按 U3 重跑。AI 不可用不能阻碍正常的手动冲突处理。
