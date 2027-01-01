# Refra Pro · 上游同步工具

完整操作流程、权限、冲突恢复和限制见 [同步手册](../../docs/refra-pro/sync.md)。

- `upstream_sync.py plan --dry-run`：查询最新稳定 release，可用 `--tag` 继续指定版本。
- `upstream_sync.py merge --tag TAG --commit SHA --dry-run`：只预览计划。移除 `--dry-run` 才创建本地同步分支；`--push` 使用 origin，已有分支严格只读。
- `validate.py --base TRUSTED_SHA --candidate PATH --tip TIP --upstream SHA`：静态门槛、脚本测试、主机单元测试与无签名全变体编译。`--stage static` 仅静态检查和脚本测试，`--dry-run` 只检查和枚举，不编译。
- `report.py conflict|failure --dry-run`：渲染工作流传入的诊断，预览不调用 API。
- 仓库根目录运行 `python3 -B -m unittest discover -s scripts/refra-pro/tests -v`；网络 API 使用 mock，Git 写入和冲突均在临时仓库中测试。

默认仍为仅验证；M6.3 显式开启条件为 `UPSTREAM_AUTO_RELEASE=true`、默认分支受保护且允许正常快进、`REFRA_OVERWRITE_ACCEPTED_SHA` 对应通过设备验收的完整提交，以及[正式密钥和证书配置](../../docs/refra-pro/release.md)。`validate.py --release` 使用同一套分片，额外要求验收提交是可信基线祖先、Pro 和对应钩子未变、实际覆盖事务测试报告未缺失/跳过。只允许在无密钥、可丢弃的候选构建环境使用；批准版本的 ARM64 NoML Release APK 由 `online:Arm64-v8a` 分片暂存到工作目录下 `outgoing/`。

`promotion.py guard/stage/promote` 只运行可信默认分支的脚本，签名器只接收 APK。签名和发布各自复核远端 tip、上游 tag、分支保护和默认分支；Git 先核实祖先，再以精确旧 SHA 租约做原子快进。发布成功后仅提交基线文件，再由状态报告作业处理本 tag 的机器人 issue。Git、Release API 和 issue 无法跨服务原子提交；若快进后失败，选择原运行的 **Re-run failed jobs**，复用同一个已签名 artifact ID，不覆盖其他文件、tag、草稿或提交。发布后基线更新失败会单独报 `post-release`。资产过期、分支被移动或内容不符需人工审核，不会自动强推或降级。`--dry-run` 不执行发布变更。

`ai_conflict.py` 是独立、默认关闭的手动建议流程。不上传本地设置和密钥；只发送公开 Kotlin 源码中的冲突块，需 `AI_CONFLICT_ASSIST=true`、`REFRA_AI_ENDPOINT`（HTTPS chat completions URL）、`REFRA_AI_MODEL` 和 `REFRA_AI_TOKEN` secret。模型建议在 `ai-suggestion/*` 分支创建草稿 PR；完整校验在独立无密钥 runner 上执行。AI 标记提交不能自动晋级。
