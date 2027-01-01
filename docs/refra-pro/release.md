# Refra Pro 手动签名和发布

[签名与 Latest 工作流](https://github.com/AnnaofArendelle/Refra-Pro/actions/workflows/refra-pro-latest.yml) 必须从受信任的默认分支 `refra-pro` 手动运行。默认不勾选 `publish_latest`：重新执行上游钩子检查、单元测试和 ARM64 NoML Release 编译，用一次性密钥验签，不公开发布，不上传试签名 APK。[仅构建工作流](https://github.com/AnnaofArendelle/Refra-Pro/actions/workflows/refra-pro-release.yml) 仍可单独运行。

**公开发布的前提：** 先通过真机试用并批准 M4，再实现安全覆盖和恢复、通过该事务的故障测试，以及完成真机和 WebDAV 验收。公开发布分支要求实际产生未被跳过的 `OverwriteTransactionTest` 测试报告；缺失时停止。M6.2 的[上游同步](sync.md)仍独立，只验证候选，不自动合入、签名或发布；80 个上游变体的检查不由这条手动 ARM64 路径替代。

## 一次性正式签名配置

在你控制的可信电脑上执行，不在聊天、公共仓库、工单、CI 日志中传输私钥或密码。先关闭 shell 跟踪，准备安全的密码管理器和至少两份加密离线备份。以下命令会在**你的电脑**上生成 PKCS12 文件，不在 CI 中生成或写入 keystore 文件。实际发布前应确认自己控制备份，且能读取密钥。

```bash
umask 077
keytool -genkeypair -storetype PKCS12 -keystore refra-pro-release.p12 \
  -alias refra-pro -keyalg RSA -keysize 4096 -validity 10000 \
  -dname 'CN=Refra Pro Release'
keytool -list -v -storetype PKCS12 -keystore refra-pro-release.p12 -alias refra-pro
```

使用 `gh auth status` 确认登录，在 Linux 上将文件编码直接通过管道传给 Secrets（macOS 可用 `base64 < refra-pro-release.p12 | tr -d '\n'`）。其余三个 secret 通过 CLI 交互输入，不将密码放在命令参数中。通常 `keytool` 创建 PKCS12 使用同一个库密码和私钥密码；别名为 `refra-pro`。

```bash
repo=AnnaofArendelle/Refra-Pro
base64 -w0 refra-pro-release.p12 | gh secret set REFRA_KEYSTORE_B64 -R "$repo"
gh secret set REFRA_STORE_PASSWORD -R "$repo"
gh secret set REFRA_KEY_ALIAS -R "$repo"
gh secret set REFRA_KEY_PASSWORD -R "$repo"
gh variable set REFRA_CERT_SHA256 -R "$repo" --body '<keytool 输出的证书 SHA-256 指纹>'
```

证书指纹可公开，独立配置且要核对；它不是私钥，也不是 APK 文件哈希。正式签名只在隔离 job 读取上述 secrets，在 JVM 内存加载 PKCS12 并验证证书与 v2/v3 签名。发布 job 只获得验过的 APK 和校验清单，不持有签名 secrets；仅它有 `contents: write`。不要为候选上游分支配置签名或发布权限。

## 第一次发布或从失败继续

1. 在真机与 M4 验收全绿且签名已配置时，从默认分支点击 **Run workflow**，显式勾选 `publish_latest`。版本仍来自经过审核的基线记录；APK 的版本名、ABI 偏移后 versionCode 必须对应。正式版 `app.refrapro` 与早先的 `.debug` 试用包是不同应用，不会自动迁移数据。
2. 验证通过后，先建草稿，再上传 APK、`SHA256SUMS`、`CHANGELOG.md`，比对 GitHub 报告的 SHA-256，最后公开并标记 Latest。已公开版本不会被覆盖，也不会移动 tag。
3. 草稿阶段失败时，从**同一次 Actions 运行**重跑失败的发布 job，复用它的签名产物。不要用不同内容覆盖同名资产，也不要手动跳过签名和测试；若默认分支或产物已变，先检查草稿差异，按需要另选新版本。发布脚本 `--dry-run` 不写入 GitHub。

## 回滚

保留之前的 Release APK、校验清单和对应证书指纹。先结束优化批次、处理历史里的恢复任务，并把重要原件备份到独立位置。确认旧 APK 的哈希和证书，再测试系统是否允许降级。Android 通常拒绝较低 `versionCode` 的原位安装；卸载会清除应用数据库、设置、授权和私有恢复资料。**不要为了降级而卸载一个仍有待恢复事务的应用。** 可用同一证书签发更高 `versionCode` 的修复版本，保留现有安装数据（仍须验证数据库兼容性）。

丢失签名私钥会阻止应用原位升级；普通侧载不会因更换 GitHub Secret 自动接受新证书。密钥泄露或需要轮换时先停止发布，再评估兼容和设备策略，不能只更改期望指纹后继续。
