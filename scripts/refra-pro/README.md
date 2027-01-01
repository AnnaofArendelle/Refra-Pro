# Refra Pro · 上游同步工具

完整操作流程、权限、冲突恢复和限制见 [同步手册](../../docs/refra-pro/sync.md)。

- `upstream_sync.py plan --dry-run`：查询最新稳定 release，可用 `--tag` 继续指定版本。
- `upstream_sync.py merge --tag TAG --commit SHA --dry-run`：只预览计划。移除 `--dry-run` 才创建本地同步分支；`--push` 使用 origin，已有分支严格只读。
- `validate.py --base TRUSTED_SHA --candidate PATH --tip TIP --upstream SHA`：静态门槛、脚本测试、主机单元测试与无签名全变体编译。`--stage static` 仅静态检查和脚本测试，`--dry-run` 只检查和枚举，不编译。
- `report.py conflict|failure --dry-run`：渲染工作流传入的诊断，预览不调用 API。
- 仓库根目录运行 `python3 -B -m unittest discover -s scripts/refra-pro/tests -v`；网络 API 使用 mock，Git 写入和冲突均在临时仓库中测试。

M6.2 到验证为止，没有自动合入、签名、打标签、发布、关闭 issue 或更新基线的路径。
