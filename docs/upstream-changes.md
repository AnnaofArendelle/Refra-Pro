# Refra Pro · 上游修改清单

基线 `IacobIonut01/ReFra` 6.0.2 (`06df2632d59f972abb777bf5f724f5de4b3ed2c9`)。本地分支 `refra-pro`；非官方 Android fork，不迁移上游 Kotlin 包或原数据库。品牌名 Refra Pro，applicationId `app.refrapro`（调试版 `.debug`），独立 provider authority。保留模式不写原件；M4 涉及原件写入，必须单独验证，不能从本清单推断已验收。

## 如何取得精确 diff

在仓库根目录运行，按表中路径限定文件即可。版本更新时须将下列参考 tag 一并更新。机器可读锚点见 `scripts/refra-pro/hook_manifest.json`。

```sh
git diff --name-status 6.0.2 HEAD -- app gradle settings.gradle.kts
git diff 6.0.2 HEAD -- app gradle settings.gradle.kts
git diff 6.0.2 HEAD -- 'app/**/strings.xml'
git diff --exit-code 6.0.2 HEAD -- 'app/**/FreeUpSpace*.kt' 'app/**/CloudDownload*.kt'
```

| 编号 | 路径（`…` 仅省略 `kotlin/com/dot/gallery/`） | 差异和复核要点 |
|---|---|---|
| H1 | `settings.gradle.kts`、`gradle/libs.versions.toml` | 引入 pro:api/engine/app 和 AndroidX 别名，沿用 Media3 1.11.0。 |
| H1 | `app/{commonApp,core/ui,feature/settings}/build.gradle.kts` | 仅依赖契约，业务代码不反向依赖上游 UI。 |
| H2、H10 | `app/androidApp/build.gradle.kts` | 应用壳安装 pro:app；变体 ID、provider、APK 名、版本、CI 无签名模式。检查四类 build type 的 BuildConfig 与清单 authority 一致。 |
| H2 | `app/{commonApp,core/ui,feature/setup}/src/**/strings.xml` | 114 份现有资源，仅 `app_name` 一行；覆盖 Android 与 Compose 的各语言独立翻译，避免切语言后显示上游名称。 |
| H3 | `app/feature/settings/src/commonMain/…feature/settings/ui/SettingsScreenContent.kt` | 仅安装运行时的设备显示独立设置入口。 |
| H4 | `app/core/ui/src/commonMain/…core/presentation/components/MediaImage.kt` | 读共享的资格快照，不在格子中查询文件；显示在左上角，选择态让位。 |
| H5 | `app/commonApp/src/androidMain/…cloud/sync/CloudUploadWorker.kt` | 入队前、执行前、远端命中后复核；跳过不记成功。 |
| H6 | `app/commonApp/src/webdav/…cloud/webdav/WebDavMediaProvider.kt` | 普通上传和复制相册都改用独立临时快照；PUT 前复核；拒绝时无原件回退。 |
| H7 | `app/commonApp/src/androidMain/…cloud/ui/backup/CloudBackupDashboard{Screen,Content}.kt` | 读取并按账户展示最近跳过原因。 |
| H8 | `app/androidApp/src/main/…GalleryApp.kt`、`app/commonApp/src/androidMain/…ui/theme/AppThemeLocals.kt` | 调度前装载运行时，WorkManager 初始化后恢复；根节点提供语言和资格。 |
| H9 | `app/androidApp/src/main/AndroidManifest.xml`、`app/commonApp/src/androidMain/res/xml/{locales_config,backup_rules,data_extraction_rules}.xml` | en/zh-CN、AppCompat 旧版持久化、前台服务基础权限；排除 Pro 数据库及配置的云备份和设备迁移。分享别名由 Pro 库合并，默认禁用。 |

## 新增文件与归属

- `pro/api`：无上游业务依赖的 KMP 桥接和 Android 门禁协议。`pro/app`：`dev.refrapro.app` 下的设置、SQLite 与发布回执、批任务、资格判断、系统分享、徽标刷新。`pro/engine` 是第三方引擎快照，不合并其更新器或替换器。
- `scripts/refra-pro`、`.github/workflows/upstream-sync.yml`、`upstream-base.json`：统一升级与校验入口，默认只验证。`refra_pro_tag` 为版本规划，不代表已打 tag 或发布。手动构建使用 `refra-pro-release.yml`，手动验签/发布使用 `refra-pro-latest.yml`；不要使用原版 `stable.yml` 分发本分支。维护者须复核任务触发、权限和签名边界。
- `pro/app` 内覆盖事务涉及日志格式、私有隔离副本、恢复和到期清理；升级前对所有未完成状态保存测试夹具。新版应能重读旧版回执，未知格式保留隔离字节并明确报错，恢复未完成前不能以卸载回滚。审核 H5/H6 在写入期间仍阻止把残片当成小文件、H8 是否在普通上传前接入待恢复项识别；重新检查旧系统逐项授权和批量系统授权引导。
- [升级手册](refra-pro/sync.md) · [真机及 WebDAV](refra-pro/device-smoke.md) · [覆盖、授权和故障注入](refra-pro/overwrite-acceptance.md) · [签名、发布与回滚](refra-pro/release.md) · [依赖和许可证](refra-pro/dependencies.md)。

手工 rebase 仅限独立的本地试验分支：确认历史完整、备份原分支，fetch 并校验目标 tag，再在试验分支执行 `git rebase --onto <目标提交> 6.0.2`，逐个核查 H1–H10 和所有新增上传点。冲突无法确认时 `git rebase --abort`。**不要在自动化 sync 分支上 rebase**，该分支依赖双父合并历史；按升级手册续跑。引擎单独更新：固定其新 tag，对比 engine、model 与 storage 裁剪范围，复查 NOTICE、依赖和全部引擎/产物测试。
