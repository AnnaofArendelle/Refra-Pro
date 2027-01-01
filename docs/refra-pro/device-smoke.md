# Refra Pro · Android 真机验证手册

Refra Pro 是非官方分支。**总开关和 WebDAV 门禁是两个独立开关**。关掉任意一个都会恢复 ReFra 的正常上传，包含原件。先用隔离测试账户和样本，切勿连接生产备份。关闭优化功能不会撤回已上传内容。本文只在副本上做冒烟；涉及原件写入时先按 [M4 专项矩阵](overwrite-acceptance.md) 建立独立备份。

本文是测试步骤，不是通过证明。每一行按 `未测 / 通过 / 失败 / 阻断` 记录；不能以测试环境缺失标为通过。模板：

| 用例 | Git SHA / APK SHA-256 / 版本 | 设备、API、权限、编解码器 | 输入 / 阈值 / 账户 | 预期与实际 | 证据位置、日期、执行人 | 结论 |
|---|---|---|---|---|---|---|
| 例：W1 | 待填 | 待填 | 待填 | 待填 | 仅脱敏摘要 | 未测 |

## 安装与对照

使用 x86-64 Linux、JDK 21、Android SDK 37.2、NDK 29.0.14206865 和 CMake 3.31.6。Gradle 可按上游固定的 daemon criteria 下载 JBR 21。不要提交 local.properties 或密钥。在线构建须保留 `OFFLINE=false`、`INCLUDE_WEBDAV=true`。

```sh
./gradlew :pro:engine:testDebugUnitTest :pro:app:testDebugUnitTest
./gradlew :app:androidApp:assembleArm64-v8aNoMLDebug
adb install -r app/androidApp/build/outputs/apk/arm64-v8aNoML/debug/*.apk
```

若输出目录由 AGP 重命名，使用任务报告中对应的 APK。arm64 真机安装 `app.refrapro.debug`；与 `com.dot.gallery` 可并存。不要卸载旧应用或替换生产密钥。确认首次启动与 ReFra 6.0.2 对照：除名称、包标识、非官方声明及设置入口外，分享目标、徽标、压缩任务和门禁均不启用。

## 保留模式与语言

1. 准备全新相册：一张小 JPEG、一张 > 2 MiB 的照片、一段 > 20 MiB 的 MP4、一张损坏图片。另放入方向 6/8、拍摄时间、GPS 与透明通道样本。记录原件的 SHA-256、路径、大小、修改时间和媒体 ID。
2. 设置 → Refra Pro。先选简体中文，测试中英文即时切换、系统语言改变、重启和关闭总开关。检查主界面、设置、独立查看器、备份面板和历史；系统授权弹窗不要求跟随应用语言。
3. 开启手动压缩和徽标。勾选多个相册，再展开单个相册增减媒体。确认只写入 `Pictures/Refra Pro/` 或 `Movies/Refra Pro/`。逐项重算原件哈希和修改时间，不得变化。检查拍摄时间、视觉方向、可解码性、视频时长/音频、保留与移除 EXIF 两种策略。无收益和失败不产生大文件通行证。
4. 从系统分享单张、多张、视频。确认前不得排队，取消不产生副本；拒绝权限或空间不足要有可见错误。中途结束进程，再打开应用，核对历史和相册没有重复发布。撤销图片或视频权限后检查列表和门禁。Android 14+ 测部分照片授权。

## 两个隔离的 WebDAV 账户

在联网的测试主机安装 rclone、adb，连接授权的测试手机。以下使用独立终端进程和回环地址，密码仅供临时测试。

```sh
D=$(mktemp -d)
mkdir "$D/a" "$D/b"
rclone serve webdav "$D/a" --addr 127.0.0.1:18081 --user test-a --pass local-test-a -vv --log-file "$D/a.log" & A=$!
rclone serve webdav "$D/b" --addr 127.0.0.1:18082 --user test-b --pass local-test-b -vv --log-file "$D/b.log" & B=$!
adb reverse tcp:18081 tcp:18081
adb reverse tcp:18082 tcp:18082
```

在手机先启用 **阻止未优化的 WebDAV 上传**，再添加 `http://127.0.0.1:18081/` 和 `http://127.0.0.1:18082/`，分别使用上述账户。只为两个测试账户启用样本相册与两个 Refra Pro 产物相册。本地 HTTP 仅供回环冒烟，生产环境请用 TLS。

每例使用新的远端子目录或测试服务器实例，先记录空目录基线和时间。A、B 指向不同目录；禁用自动释放空间。为图库测试包授予需要的读取和局域网权限。先用浏览器外的 WebDAV 客户端或以下命令检查 207 响应；**服务端日志必须能看到一次已知允许的 PUT** 才能将“没看到被拒绝的 PUT”当作有效证据。若 rclone 版本无法记录 HTTP 动词，在本机受控代理只记录方法、路径和状态码；禁止记录 Authorization 或请求体。

```bash
curl -fsS -o /dev/null -w '%{http_code}\n' -u test-a:local-test-a -X PROPFIND -H 'Depth: 0' http://127.0.0.1:18081/
curl -fsS -o /dev/null -w '%{http_code}\n' -u test-b:local-test-b -X PROPFIND -H 'Depth: 0' http://127.0.0.1:18082/
adb reverse --list
# 对照阈值编辑器中的 MiB：将例中的整数替换成实际文件大小，分别设置等号、低 1 B。
python3 -c 'from decimal import Decimal; n=2097153; print(Decimal(n)/2**20, Decimal(n-1)/2**20)'
```

| ID | 操作 | 合格结果及反例 |
|---|---|---|
| W1 | 同时选择大原件、小文件、手动压缩的副本，A 自动、B 手动备份，再反向交换。检查徽标、备份面板和两个目录 | 仅小文件与合格副本到达；大原件无 PUT，按账户给出原因，无成功备份回执。徽标不是已备份标记。 |
| W2 | 用无记录且大小非零的同一文件，按上面命令设置阈值。先设低 1 B、再设等号，照片与视频分开测 | 第一轮拒绝，等号放行；0 字节、读取失败、未知类型不能作为“小文件”。无收益或失败不授予其他大原件资格。 |
| W3 | 阈值设 0。用独立编辑器修改已压缩副本，另测同大小同秒内改变内容、仅触及 mtime 不改字节、撤回权限 | 收到变更通知后先撤徽标；重验 SHA-256 后只有未改字节且身份仍匹配者可恢复。编辑后的字节既不入队也不能开流。以实际记录的大小、mtime、哈希证明夹具生效。 |
| W4 | Debug 在 `CloudUploadWorker.executeUpload`、`ProAndroidGate.stage`、`beforePut` 入口分三轮暂停工作线程，在独立编辑器改文件或调低免压阈值再继续 | 确认每轮实际停在预期位置。执行、源开流、PUT 前复核分别拒绝过期资格。发送开始后修改原件时，服务端最多只能收到已校验的原快照，绝不能混入新字节。 |
| W5 | 停用 A 的 adb reverse 端口再发起备份，断开前后修改文件；恢复端口，重试、强停并重开、重启设备；切 Wi-Fi/移动网络再测 | B 成功不为 A 授权。重启后重建 adb reverse，先确认服务连通和备份网络策略允许，不能把断网或账户暂停当成门禁生效。每次重试都复核。 |
| W6 | 移动到 Pro 未选但上游已启用备份的相册；尝试复制到远端相册、旋转后回传；在 A 手工预放一份与大原件完全相同的文件 | 相册范围不豁免门禁；临时 URI 身份不明应拒绝。远端命中不能替本地未优化项生成新的成功记录。手工预置字节不用于 W8。 |
| W7 | 下载成功上传的产物到一个不参与备份的测试位置；`adb pull` 后与服务器同一文件 `cmp` | 哈希、字节完全一致，无重新压缩。使用门禁前后不同目标路径验证，避免命中已有下载。 |
| W8 | 两端都已备份的同一副本先做正对照扫描；只改变 B 端测试文件一字节、保持大小，再扫描。确认样本在年龄/收藏筛选范围内 | B 不匹配时不可清理；从未上传且无相同远端内容的大原件也不可清理。只看扫描结果，不确认删除。已有完全相同的备份仍按上游字节规则判定。 |
| W9 | 在支持 M4 的测试包上同时跑半写、回退或待重授权场景，查看两个账户和备份面板；隔离环境中另测关闭 Pro/门禁时仍处于恢复中的残片 | 发布未完成的副本、覆盖中的残片和隔离原件不能因新大小变小而上传。未支持 M4 时标记 `阻断`，不得将 W1 作为此项证明。 |

```bash
# 每一轮用不同文件名保存清单。记录禁传文件的路径及修改前后的哈希；不能只看最终目录，失败后删除也可能已经外传。
find "$D/a" "$D/b" -type f -exec sha256sum {} + | sort > "$D/after-W1.sha256"
# W5 断开后再恢复映射（中间在设备进行相应操作）：
adb reverse --remove tcp:18081
read -r -p '已在 A 断开期间备份并修改样本？完成后回车恢复映射。' _
adb reverse tcp:18081 tcp:18081
# W7 手工输入已核对的路径：
read -r -p '下载到手机的副本路径：' PHONE_FILE
read -r -p 'A 端对应文件相对路径：' SERVER_FILE
adb pull "$PHONE_FILE" "$D/download.bin"
cmp "$D/download.bin" "$D/a/$SERVER_FILE"
```

结束时先停止所有测试账户的自动备份和待发任务，确认选中的是本次服务进程，再执行：

```sh
adb reverse --remove tcp:18081
adb reverse --remove tcp:18082
kill "$A" "$B"
```

`adb reverse` 只证明本地 HTTP WebDAV 路径；若验收目标包括 Nextcloud、ownCloud，各需真实隔离账户重复 W1、W3–W8，不能把模拟服务器等价为服务器特有行为。保留启动版本、设备、编解码器、输入、实际结果和脱敏日志。

## 6.0.2-pro.2：大批次、覆盖、清理一次验收

使用同一份已验签的 ARM64 `app.refrapro` 候选包执行下列步骤和 [覆盖故障矩阵](overwrite-acceptance.md)，记录同一组提交 SHA、APK SHA-256 和设备信息。**不再单独验收旧版 `b94c37a`。** 若从同证书旧候选升级，先确认没有未恢复事务、重要照片另有备份，再 `adb install -r <新版.apk>`；不要卸载、不要清数据。下文针对正式包名，若运行 Debug 断点测试应明确切换包名，不能把 Debug 结果当作候选的实机证据。

### 大批次基线与观测

先准备独立测试账户，关闭自动释放空间。选一张可安全删除、不含个人信息、能明显压小的 JPEG `sample.jpg`。用下面的命令在**测试主机新建目录**生成 3,000 张；第二轮改为 5,000 张，使用不同批次目录。复制前核算设备空间（含输入、压缩副本和隔离原件），不足则先换小样本或设备，不要占满生产手机。相同内容用于压测不同的 MediaStore 行，不表示跨 URI 自动去重。

```bash
set -euo pipefail
PKG=app.refrapro
N=3000
CASE=$(mktemp -d)
mkdir "$CASE/media"
python3 - "$N" "$CASE/media" <<'PY'
from pathlib import Path
import shutil,sys
for number in range(int(sys.argv[1])):
    shutil.copyfile('sample.jpg', Path(sys.argv[2]) / f'QA-{number:05}.jpg')
PY
adb shell df -h /sdcard
adb push "$CASE/media/." "/sdcard/Pictures/RP-${N}-$(basename "$CASE")/"
# 用图库重新扫描或重启测试机，待相册可见数量等于 N，再开始记录。
adb shell dumpsys package "$PKG" > "$CASE/package.txt"
adb shell dumpsys meminfo "$PKG" > "$CASE/memory-before.txt"
adb logcat -b main -b system -b crash -v threadtime -T 1 > "$CASE/run.log" & LOG_PID=$!
```

| 项 | 在同一新版上执行 | 核对证据 |
|---|---|---|
| B1 | 先保留模式，整册选择 3,000 项；再新建一批 5,000 项。徽标关闭/开启各测，处理中滚动时间线、切后台并返回。 | 通知进度单调、末项达到总数；完成/无收益/本来就小/失败/取消之和为 N。原件哈希与时间不变。不能用仅打开选择器代替跑完批次。 |
| B2 | 每处理约 500 项及结束后，在同一终端执行 `adb shell dumpsys meminfo "$PKG" >> "$CASE/memory-samples.txt"`，注明进度；记录 Java Heap、Native Heap、总 PSS、进程 PID。 | 观察预热后的回落及峰值，不以单次总内存作判据。后台重启后核对恢复进度、不重复产物。为避免混淆，另测中等分辨率实拍样本。 |
| B3 | 打开优化历史、原件恢复，连续点击加载更多并刷新，包含相同时间戳数据，检查 100 条首屏、窗口滑动和回到最新。 | 分页顺序稳定，无丢行/重行；待恢复项仍可授权或导出。执行 A1–A9 与 F1–F10，优先使用少量测试件验证回滚，未验证前不要覆盖大批真实原件。 |
| B4 | 使用测试时钟夹具跑满 30 天前后；另在有真实到期数据的设备启动应用或等待 WorkManager。检查 `adb shell dumpsys jobscheduler`，不要变更生产机系统时间。 | 满期的已结束批次保留一次摘要，不提前清理或漏计。隔离副本仅在提交满 30 天、身份和内容仍匹配、无待恢复事务时回收；权限丢失、卷离线、第三方编辑及未知状态均保留。每日调度可能受省电策略延后。 |
| B5 | 重跑 W1–W9。同一账户同一目录先成功 PUT，记录日志；明细和成功回执剪枝后，在远端内容未变时重跑备份。另对未完成发布、体积小于阈值的条目触发备份。 | 已备份项不产生第二次 PUT，未完成项仍拒绝。原有远端校验可能重新读取内容；不要把 GET/PROPFIND 误计为 PUT。分账户检查拒绝记录最多 200 条。 |

### 崩溃、ANR 或进程消失

```bash
adb shell dumpsys meminfo "$PKG" > "$CASE/memory-after.txt"
adb logcat -b crash -d -v threadtime > "$CASE/crash.log"
adb shell dumpsys activity exit-info "$PKG" > "$CASE/exit-info.txt" # Android 11+
kill "$LOG_PID"
```

若仍崩溃，**暂停归因，先提供脱敏后的 logcat 崩溃栈**：从 `FATAL EXCEPTION` 及进程行到所有 `Caused by` 和末帧；原生崩溃附 `Fatal signal` 和 backtrace。附上触发时间、API/机型、版本、模式、条数、进度、徽标与剩余空间。若无 Java 崩溃栈，保留退出原因、ANR/系统内存记录，注明未取得栈；不据此猜测 OOM 或数据库故障。不要在公共 Issue 提交私密路径、媒体、凭据或原始完整日志。

## 边界与限制

- 保留模式不原位替换。视频只输出 MP4，硬件/容器限制和位置、额外轨道变化受 Photo Compressor 引擎约束。
- 无法证明身份的临时 URI（例如部分远端旋转结果）在开启门禁时拒绝。系统媒体索引/变更通知可能延迟，徽标不是最终授权；开流仍用实际字节。开启门禁或徽标会增加大文件读取量。
- 系统若重写拍摄时间而无法验证，将记为失败；已可见的副本不会被强删。不能证明归属的待发布项留给系统清理。支持的 EXIF 受格式、平台权限和媒体提供方脱敏约束。
- 只约束 WebDAV/ownCloud/Nextcloud；其他协议与下载、FreeUpSpace 沿用上游。小文件无需压缩，故小原件也可能正常上传。已存在远端内容不会被回收。
- M6.2 不合入主分支、不打标签、不签名发布。不能把脚本测试、静态检查或设备外构建当作系统权限、硬件转码或真实服务器验收。
