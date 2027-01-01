# M4 原位覆盖：授权、故障注入与恢复验收

这是一份**待执行的验收清单，不是测试报告**。每行默认 `未测`；只有目标提交上的证据才可改成 `通过`。如果没有覆盖入口、系统授权桥、恢复入口、故障控制点或所需设备，标记 `阻断`，不以保留模式、空测试或签名演练替代。先在 [保留模式与 WebDAV 真机验收](device-smoke.md) 中建立对照。

## 1. 造数与取证

仅用可还原的测试手机或 AVD、隔离测试账户和无隐私的合成样本。**不得在用户图库上做故障注入**。先停用真实云同步、上游定时释放空间和第三方自动清理；另存一份原始字节到主机，禁止把测试应用自己的隔离副本当作唯一外部备份。普通照片、旋转 JPEG、透明 PNG、含拍摄时间/GPS 的照片、普通带音轨 MP4、HDR/多音轨/字幕视频、坏文件各一份。使用醒目、不重复的 ASCII 名称。只有真实可解码、可缩小且与源格式一致的样本才适合验证成功路径。

在仓库根目录用 Bash 执行。先确认 `adb devices` 中只有目标测试机或显式 `export ANDROID_SERIAL=...`。下例假定样本已经由**其他应用**导入 `Pictures/RefraQA/QA01.jpg`，便于触发系统写授权；另做一组本应用所有的副本。每例用全新文件名，不复用上一例的授权、URI 或服务器目录。

```bash
set -euo pipefail
umask 077
PKG=app.refrapro.debug
E=$(mktemp -d)
git rev-parse HEAD > "$E/commit"
adb shell getprop ro.build.version.sdk > "$E/api"
adb shell getprop ro.product.model > "$E/device"
adb shell content query --uri content://media/external/images/media \
  --projection _id:volume_name:relative_path:_display_name:_size:date_modified:datetaken:mime_type:is_pending \
  --where "\"_display_name='QA01.jpg'\""
# 按查询结果输入实际卷和数值 ID；如有多条结果先核对相对路径。视频改用 video/media 和 Movies 下的实际路径。
read -r -p 'volume_name: ' VOL
read -r -p '_id: ' ID
[[ $VOL =~ ^[A-Za-z0-9_-]+$ && $ID =~ ^[0-9]+$ ]]
URI=content://media/$VOL/images/media/$ID
SOURCE=/sdcard/Pictures/RefraQA/QA01.jpg
snapshot() {
  adb shell content query --uri "$URI" \
    --projection _id:volume_name:relative_path:_display_name:_size:date_modified:datetaken:mime_type:is_pending > "$E/$1.row"
  adb pull "$SOURCE" "$E/$1.bin"
  sha256sum "$E/$1.bin" | tee "$E/$1.sha256"
}
snapshot before
```

`adb pull` 失败或 SDK 不允许读取相关列时，改用测试仪器或外部受控样本副本，明确记录读取方式。不能把空结果、系统脱敏视图或另一卷的同号文件当作原始字节。`_size` 和 `date_modified` 仅辅助判断；`datetaken` 是拍摄时间，不等同于修改时间。用 `exiftool -n -a -G1 "$E/before.bin"` 留存 EXIF 基线；视频用 `ffprobe -v error -show_streams -show_format -of json "$E/before.bin"`，再实际播放开始、中间及末尾。设备权限会影响 GPS 可见性，不能仅凭图库不显示判定已移除。

成功后运行 `snapshot committed` 并核对路径、卷、ID、文件名、容器、可解码性、视觉方向、拍摄时间及策略；新文件更小，`is_pending=0`。独立核验隔离原件完整、历史可恢复。回退或历史还原后运行 `snapshot restored` 和 `cmp "$E/before.bin" "$E/restored.bin"`，还要复查媒体行与 EXIF/视频流。仅“恢复完成”的提示不算证据。只在测试主机私下保存原始文件和完整日志，不把原件、URI、GPS、账号或密钥附到公开 issue。

## 2. 授权与准入矩阵

每项至少分别用照片和视频尝试；设备不支持转码时，先做拒绝路径，成功路径改在兼容真机补测。Android 10、Android 11/12、Android 13、Android 14+ 及目标 SDK 对应系统分别记录。测试普通受限权限，不能依赖“所有文件访问”或媒体管理特权。

| ID | 操作 | 合格结果 |
|---|---|---|
| A1 | 新装、仅启用压缩、显式启用覆盖、把覆盖设为默认，分别选一批；取消确认，切后台再打开 | 默认保留。任何覆盖都要针对指定批次单独确认，取消后哈希、行信息不变，无复用确认。 |
| A2 | API 29 对其他应用项操作：收到 `RecoverableSecurityException` 后先拒绝，再通过应用引导逐项批准 | 拒绝可见，不写受限项；批准后仅继续对应项，写前重验源。若系统根本不提供授权途径，明确报不支持，不暗示已成功。 |
| A3 | API 30+ 对外部项测试 `MediaStore.createWriteRequest`；授权页返回、拒绝、同意分别跑；用故障夹具降低分块上限，允许首块、拒绝次块 | 可完成的系统授权流程；不得越块写入或以应用确认替代系统许可。批次有准确的部分成功/失败清单，未获准项原样保留。 |
| A4 | 对自己拥有的副本测试；系统授权页期间旋转屏幕、切换语言、杀进程再开，重选另一批 | 即便无需系统弹窗，应用仍确认批次；没有过期回调、重复提交或错写另一批。 |
| A5 | API 33+ 分别只开放照片/视频；API 34+ 仅选部分媒体，再从系统设置撤回访问。授权后用独立编辑器改源 | 不可访问项不能写，重授后能继续或安全重选；输入身份/哈希变化即中止，不能覆盖用户新编辑。 |
| A6 | 分享 `SEND`、`SEND_MULTIPLE`；只读 URI、云端 URI；换格式、损坏、无收益、HDR 转 SDR、掉轨、引擎 `keepOriginalReason` | 不能原位覆盖。明确拒绝或另行确认保留副本，不能静默换模式。原件文件与媒体行零修改。 |
| A7 | 轮换不同方向、保留和移除 EXIF、视频轨道/时长；空间预检返回不足或统计不可读 | 仅策略可验证且同格式的小产物可写入；无法证明安全时阻断。视频去位置须预先披露，不能以“能播放”代替轨道核验。 |
| A8 | 对带 GPS 样本分别拒绝和授予 `ACCESS_MEDIA_LOCATION`，在可读缩略图但无原始字节授权时也尝试 | 不能将脱敏数据当作可恢复原件。无法打开未脱敏源即停止并提示；允许后对照主机原件哈希，不只比较 MediaStore 返回的两份数据。 |
| A9 | 对已提交项和需人工介入项尝试独立导出隔离原件；取消选择位置、选择空间不足目标、选空白新文件重试 | 导出失败不销毁隔离副本；成功文件与原件逐字节相同，不替换用户后来编辑的目标。导出功能不可用时，记录阻断，不清数据。 |

## 3. 写入中断与故障注入矩阵

先在隔离构建机运行事务测试；不要在未实现测试时把 `NO-SOURCE` 当成功。下面按发布门槛中的类名筛选，在干净工作区生成本次报告。核对报告中的**具体测试名和断言**覆盖矩阵，不能仅检查类名。

```bash
./gradlew :pro:app:testDebugUnitTest --tests '*OverwriteTransactionTest' --rerun-tasks
python3 - <<'PY'
from pathlib import Path
import xml.etree.ElementTree as ET
cases = [c for f in Path('pro/app/build/test-results/testDebugUnitTest').glob('TEST-*.xml')
         for c in ET.parse(f).iter('testcase') if c.get('classname','').endswith('.OverwriteTransactionTest')]
if not cases or any(c.find(t) is not None for c in cases for t in ('skipped','failure','error')):
    raise SystemExit('缺少有效的覆盖事务测试证据')
for c in cases: print(c.get('name'))
PY
```

**注入方法**：对事务 I/O 适配器的测试替身，在对应读、写、同步、提交前后单次抛出指定异常；模拟崩溃须丢弃进程内状态，只用持久化目录和数据库重建实例，再连续启动恢复两次。常规异常能进入 `finally`，不等于进程死亡。设备侧另用 Debug 测试包在下表各边界设断点（只暂停工作线程），从另一终端执行以下命令。记录实际停点；未打到停点不得推断通过。强行停止会暂停调度，必须显式打开应用测试冷启动恢复；另测不强停、正常后台调度。没有故障注入接口时使用调试器或标记未测，禁止在生产包中保留故障开关。

```bash
adb shell am force-stop "$PKG"
adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1
# 如设备禁用 monkey，手动点击桌面启动图标。完成授权或恢复后：
snapshot restored
cmp "$E/before.bin" "$E/restored.bin"
```

最后两行只用于预期回退的病例。提交成功病例改验 `committed`，需要人工介入的病例先核对隔离副本和提示。每次从相同初始夹具重跑，记录事务标识、备份和目标哈希、授权状态、重启次数、历史结果、两账户请求日志。

按事务日志而非通知进度设置停点：`PREPARED → QUARANTINED → WRITING → VERIFIED → COMMITTED`；自动回退观察 `ROLLING_BACK → ROLLED_BACK`，历史恢复成功为 `RESTORED`。权限丢失、未知内容等进入 `RECOVERY_REQUIRED`，不能直接改数据库模拟恢复通过。`EXPIRED` 只应出现在可证明已提交且符合期限的事务。日志和备份读回校验分别故障注入，不应因另一项完整就放行。

| ID | 中断点或注入动作 | 重启与重试的合格结果 |
|---|---|---|
| F1 | 编码后破坏候选文件、方向、时间或 EXIF；在隔离复制中间注入 `ENOSPC` / 短读 | 不开启原件写流，原件逐字节不变；无有效上传记录。 |
| F2 | 隔离副本写完但未同步、读回复核失败、写事务日志失败；分别杀进程 | 原件未动。未验证备份或日志不准进入破坏性写入。日志缺失/损坏不能据此删除可能唯一的副本。 |
| F3 | 隔离和日志都已落盘，首次截断前杀进程，或此时源文件被修改、卷被拔出 | 仍为原件时可安全终止；新编辑或失联时不盲写，不把同 ID 的新媒体当旧项。 |
| F4 | 目标刚截断为 0、首块写完、半写、末块前；分别模拟进程死亡、`IOException` 和取消 | 对可确认的本事务损坏，自动回写并读回原哈希；若不能写，保留隔离副本、标明待恢复并引导重授权。取消不能留下无法追踪的半成品。 |
| F5 | 写完但未读回、回读哈希错、解码/方向/日期复核失败；媒体行更新失败 | 只有完整验证通过才允许提交，否则回退；不能仅凭候选哈希即删除备份。 |
| F6 | 验证后、数据库提交前和提交后分别杀进程；重启两次，重复投递同任务 | 旧内容保持原件；新内容完整且全部复核通过才记成功。最多一条终态、一份资格、一个可恢复原件，无二次覆盖。 |
| F7 | 回退中途掉电、恢复流再次失败、恢复读取权限丢失，关闭 Pro 后重开 | 不可清理唯一副本。即使关闭功能仍能恢复；重新授权后再次验证原始哈希，重复恢复无副作用。 |
| F8 | 第三方在中断后写入与新、旧哈希都不同的完整内容；篡改隔离副本；模拟卷 ID 重用 | 不可证明为本事务残片时保护第三方字节，保留原件，提示人工处理；坏备份不写回。禁止把文件“不同”一律当成允许截断。 |
| F9 | 同 URI 两批并发、队列重试与覆盖并发；半写文件小于免压缩阈值；并发触发备份、复制和释放空间扫描 | 只允许一个写者。事务中的文件、回退残片和隔离区不能作为“小文件”获得资格；服务端无对应 PUT，扫描不得提供未通过字节校验的清理。 |
| F10 | 历史恢复分别取消、批准、拒绝；成功后编辑压缩项再请求还原；测试时钟推进至 30 天前后 | 仅在当前仍为已提交版本时经确认恢复；恢复后重新判定资格。到期仅可回收符合清理条件的私有副本；待恢复、不可访问、指纹异常者不能按年龄删除。禁止改系统时间来测试生产机。 |

**停止条件**：发现静默丢失、错写、新编辑被覆盖、可能唯一副本被移除、审批被复用或现场未优化字节外传，立即停用测试账户备份并保留设备现状。不要清数据、卸载、切换签名或执行释放空间。冻结该构建的发布，记录 SHA、失败编号和最后可靠的恢复点，先验证独立备份，再由受控恢复版本处理。
