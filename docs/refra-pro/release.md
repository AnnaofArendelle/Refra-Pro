# Refra Pro 手动签名和发布

**一次构建，按制品发布。** 先在默认分支 `refra-pro` 手动运行[签名候选](https://github.com/AnnaofArendelle/Refra-Pro/actions/workflows/refra-pro-latest.yml)，勾选 `signed_candidate`。未勾选时只用一次性密钥自检。候选工作流无发布权限；[仅构建](https://github.com/AnnaofArendelle/Refra-Pro/actions/workflows/refra-pro-release.yml) 的 unsigned 包不可用于发布。验收后使用独立的[发布已验收 APK](https://github.com/AnnaofArendelle/Refra-Pro/actions/workflows/refra-pro-publish.yml)，它不运行 Gradle，不读取签名密钥，不重新签名。

**公开发布的前提：** 先核验安全覆盖和恢复、通过该事务的故障测试，以及完成真机和 WebDAV 验收，并取得用户对目标版本的确认。公开发布分支要求实际产生未被跳过的 `OverwriteTransactionTest` 测试报告；缺失时停止。[上游同步](sync.md)默认仅验证候选；只有单独批准并配置自动发布选项才可晋级。80 个上游变体的检查不由这条手动 ARM64 路径替代。

## 真机验收绑定（正式发布前必需）

先按 [M4 事务矩阵](overwrite-acceptance.md) 和 [WebDAV 真机测试](device-smoke.md) 核验实际 APK。由**用户确认该提交已通过覆盖模式真机验收**，记录完整源码 SHA、APK 哈希、测试机型与结果。此后才由有权限的发布负责人把该源码的 40 位提交 SHA 写入仓库 **Actions Variable** `REFRA_OVERWRITE_ACCEPTED_SHA`。这是人工验收凭证，不能由 CI 自动填入、用普通保留模式试用替代、用标签或 Actions Run ID 代替，也不可为了通过门槛盲设当前 HEAD。

在具备完整历史的可信检出中先做只读核对。待发提交必须是验收提交本身或其后代，且 `pro/app`、`pro/engine`、`pro/api` 的内容与验收版本无差异。变量未设、SHA 无效或不可达、任一模块已改变，均停止正式发布并重新验收。即使这三个目录相同，涉及系统权限、清理或媒体写入的上游钩子有变化时也应重新验收。

```bash
set -euo pipefail
read -r -p '用户已验收的 40 位提交 SHA: ' ACCEPTED
read -r -p '待发布的 40 位提交 SHA: ' TARGET
[[ $ACCEPTED =~ ^[0-9a-f]{40}$ && $TARGET =~ ^[0-9a-f]{40}$ ]]
git merge-base --is-ancestor "$ACCEPTED" "$TARGET"
git diff --exit-code "$ACCEPTED" "$TARGET" -- pro/app pro/engine pro/api
```

仅在确认上述验收记录属实、两项 Git 检查均成功后，在同一终端执行 `gh variable set REFRA_OVERWRITE_ACCEPTED_SHA -R AnnaofArendelle/Refra-Pro --body "$ACCEPTED"`。不能将变量配置当作真机试验本身。未达到条件时仅进行不发布的演练。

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

1. 在候选运行的 Summary 记录 `Run ID`、`Artifact ID`、`Commit`、`APK SHA-256`。下载 `Refra-Pro-verified-release` 并独立计算**所测 APK** 的 SHA-256，不使用外层 ZIP 哈希。验收通过后，除上面的 `REFRA_OVERWRITE_ACCEPTED_SHA` 外，还需由发布负责人设置 `REFRA_ACCEPTED_APK`，格式为 `运行ID:制品ID:小写APK哈希`。例如 `gh variable set REFRA_ACCEPTED_APK -R AnnaofArendelle/Refra-Pro --body "$RUN_ID:$ARTIFACT_ID:$APK_SHA256"`。不要将另一轮构建的哈希填入，即使提交完全相同。
2. 在 **Publish accepted APK** 选择默认分支，分别填入 `candidate_run`、`artifact_id`、`apk_sha256`。首次保持 `preview=true`，只读下载并核验来源、提交、制品有效期、归档摘要、APK 字节、包名、版本、ABI、对齐与证书。预演不写入仓库，不验证是否可覆盖同名版本。验收提交之后仅允许文档、工作流及发布工具的差异。
3. 预演通过且确认允许公开后，用相同输入取消 `preview`。发布 job 会重新下载同一制品 ID，检查验收凭证，再以**候选原始提交**为标签目标，上传原有 APK、`SHA256SUMS` 和 `CHANGELOG.md`。核对远端摘要后标记 Latest，并从公开地址回读 APK 核验大小及 SHA-256。
4. 缺件、过期、哈希或证书不符均阻断，不自动重建；需新候选时重新验收。草稿失败只能用同一组凭证重试。已公开的同名版本永不覆盖；若发布后回读失败，先人工核实，不要移动标签或重签。

## 回滚

保留之前的 Release APK、校验清单和对应证书指纹。先结束优化批次、处理历史里的恢复任务，并把重要原件备份到独立位置。确认旧 APK 的哈希和证书，再测试系统是否允许降级。Android 通常拒绝较低 `versionCode` 的原位安装；卸载会清除应用数据库、设置、授权和私有恢复资料。**不要为了降级而卸载一个仍有待恢复事务的应用。** 可用同一证书签发更高 `versionCode` 的修复版本，保留现有安装数据（仍须验证数据库兼容性）。

丢失签名私钥会阻止应用原位升级；普通侧载不会因更换 GitHub Secret 自动接受新证书。密钥泄露或需要轮换时先停止发布，再评估兼容和设备策略，不能只更改期望指纹后继续。

## 发布与回滚验收矩阵

下表是验收条件，**不是已完成记录**。在目标提交保存每行的运行 ID、预期/实际、APK 哈希、证书指纹、目标 tag 和证据链接。权限、崩溃恢复和真实环境试验未完成，不能因 Actions 为绿色而批准公开发布。正式密钥只能由发布负责人配置；不可从候选分支或 AI 草稿启动签名，先保护默认分支、限制发布人、审核工作流及签名器变更。禁止在真实仓库故意破坏标签、草稿、密钥或默认分支做负测。

```bash
# GitHub 发布操作全部使用模拟 API，无网络写入。再用完整套件验证静态和升级检查。
python3 -B -m unittest discover -s scripts/refra-pro/tests -p 'test_publish_latest.py' -v
python3 -B -m unittest discover -s scripts/refra-pro/tests -v
# 下列演练仅使用可信环境中的已验证未签名 APK，输出绝不能作为正式版本分发。
read -r -p 'unsigned APK: ' UNSIGNED
T=$(mktemp -d)
bash scripts/refra-pro/signing/sign.sh "$UNSIGNED" "$T/test-only.apk" --self-test
BT="${ANDROID_HOME:?}/build-tools/37.0.0"
"$BT/apksigner" verify --min-sdk-version 24 --verbose --print-certs "$T/test-only.apk"
```

| ID | 操作或故障 | 必须观察到的结果 |
|---|---|---|
| R1 | 从可信默认分支手动演练，`signed_candidate=false`；检查 jobs、日志和所有 artifacts | 无正式密钥输入；签名自检包含错误指纹拒绝，v2/v3 成功且仅一个签名者。只保留未签名构建，公开发布跳过，GitHub 上无新 tag 或 Release。 |
| R2 | 隔离测试中分别取消验收 SHA、填入非祖先提交、改变 Pro 目录、缺失 `OverwriteTransactionTest`、无有效报告、跳过或失败一例；破坏门禁锚点、改清理路径，再分别运行验证 | 正式路径签名前阻断，不交付 APK、不合入、不发布。核对 [M4 设备和故障矩阵](overwrite-acceptance.md) 与 [WebDAV 记录](device-smoke.md) 中的目标 SHA；不能用同名空测试或先前不同提交的报告代替。 |
| R3 | 测试密钥缺失、别名错误、指纹不符、签名输入已签名、包名/ABI/版本或对齐不符 | 拒绝且没有可发布输出；日志、缓存、artifact 无私钥、密码和 keystore。确认实际签名 job 与构建、发布权限分离。 |
| R4 | 运行模拟 API 测试：创建草稿后断传、同一 SHA 重跑、同名文件内容不同、远端摘要缺失、默认分支移动或同名 tag 指向不同 SHA | 相同草稿只补缺件；遇到冲突中止，不覆盖、不移动 tag、不公开未验证资产。动作失败时先查 GitHub 实际状态，公开请求已受理但响应丢失时不要重复创建。 |
| R5 | 得到正式放行后，用下方只读命令复查发布 | 最新版本 `draft=false`、`prerelease=false`，tag 解引用为经批准的 SHA，三个资产的名称、大小及 SHA-256 与该次签名 job 独立保存的清单一致。`ALREADY_PUBLISHED` 不表示当前仍为 Latest，不应把历史版本强行重新置顶。 |
| R6 | 一台专用测试机从上个正式版原位升级，另一台在干净环境安装相同证书的上一正式版，再演练修复版升级 | `adb install -r` 成功后复核数据、设置、恢复记录和资格，不以卸载重装模拟无损升级。降级拒绝是 Android 合法行为；无上一版时记“首次发布，不适用”，不能宣称可直接降级。 |
| R7 | 在待恢复事务测试夹具上模拟升级失败或版本回退 | 先导出并逐字节核验原件，保留支持当前日志版本的恢复应用；不能卸载、清数据、强行降数据库版本或覆盖仍可恢复的唯一副本。 |

```bash
# 只在已授权发布后，从受信任仓库根目录核对，严禁将命令输出中潜在的本地路径或凭据粘贴到公共工单。
set -euo pipefail
repo=AnnaofArendelle/Refra-Pro
read -r -p 'Expected release tag: ' TAG
read -r -p 'Approved commit SHA: ' TIP
[[ $TAG =~ ^[0-9]+\.[0-9]+\.[0-9]+-pro\.[0-9]+$ && $TIP =~ ^[0-9a-f]{40}$ ]]
test "$(gh api "repos/$repo/releases/latest" --jq 'select(.draft==false and .prerelease==false) | .tag_name')" = "$TAG"
gh api "repos/$repo/releases/tags/$TAG" --jq '.assets[] | [.name,.size,.digest] | @tsv'
git fetch --no-tags "https://github.com/$repo.git" "refs/tags/$TAG"
test "$(git rev-parse 'FETCH_HEAD^{commit}')" = "$TIP"
D=$(mktemp -d)
gh release download "$TAG" -R "$repo" --dir "$D" -p 'Refra-Pro-arm64-v8a-NoML-release.apk' -p SHA256SUMS -p CHANGELOG.md
BT="${ANDROID_HOME:?}/build-tools/37.0.0"
APK="$D/Refra-Pro-arm64-v8a-NoML-release.apk"
sha256sum "$APK" "$D/CHANGELOG.md" "$D/SHA256SUMS"
"$BT/zipalign" -c -P 16 4 "$APK"
"$BT/apksigner" verify --min-sdk-version 24 --verbose --print-certs "$APK"
"$BT/aapt2" dump badging "$APK" | awk '/^(package:|native-code:|sdkVersion:|targetSdkVersion:)/'
```

用预先留存的证书 SHA-256 检查签名者，不要只看“Verifies”或把一起下载的校验文件当独立信任来源。逐项确认包名 `app.refrapro`、非 Debug、ABI 和标签版号；`versionCode` 必须比上一次已发布包大。首次发布无历史 APK 可以回退，应在发布说明中明示。涉及同步分支自动合入时，另按 [升级矩阵](sync.md) 检查快速前进、基线写入和 issue 生命周期。
