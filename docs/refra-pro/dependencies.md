# Refra Pro · 来源、依赖与许可

Refra Pro 是非官方分支。原文件保留原作者声明，新增 Pro 代码按 Apache-2.0 分发。上游不为该分支提供签名、认可或支持。

| 来源 | 固定版本 | 归属及范围 |
|---|---|---|
| [ReFra](https://github.com/IacobIonut01/ReFra/tree/6.0.2) | 6.0.2 · `06df2632d59f972abb777bf5f724f5de4b3ed2c9` | IacobIonut01 及各源码 SPDX 所列作者；[Apache-2.0](../../LICENSE)。不替换原有第三方声明。 |
| [Photo Compressor](https://github.com/imabhinavdev/photo-compressor/tree/v1.0.7) | v1.0.7 · `eecbafba9377f4386b79ddbb66a6fe042d435687` | Based on Photo Compressor by Abhinav Singh. Copyright 2026 Abhinav Singh. [Apache-2.0](../../licenses/photo-compressor-LICENSE.txt) · [原始 NOTICE](../../pro/engine/src/main/assets/refra-pro/NOTICE) · [裁剪说明](../../pro/engine/NOTICE)。 |

`pro/engine` 的 `app.photocompressor` 命名空间保留上游文件结构；仅引入 Android 图像、视频引擎、模型、存储估算及相应测试。`StorageSpace.kt`、`OutOfSpace.kt` 是从存储 API 拆出的适配片段。未引入第三方 App、自动升级器、替换器、桌面 FFmpeg 或安装 APK 权限。两个 LICENSE 和原始署名以 `assets/refra-pro/` 随应用分发。

## Gradle 直接依赖增量

| 坐标 | 版本 | 用途 | 许可 |
|---|---|---|---|
| `androidx.heifwriter:heifwriter` | 1.0.0 | 设备支持时编码 HEIC | Apache-2.0 |
| `androidx.media3:media3-transformer` | 1.11.0 | 原引擎视频转码 | Apache-2.0 |
| `androidx.media3:media3-effect` | 1.11.0 | 视频效果和变换 | Apache-2.0 |
| `androidx.media3:media3-common` | 1.11.0 | 与上游播放器共享，新增显式引用 | Apache-2.0 |

复用上游版本目录：AndroidX Core、AppCompat、Activity、Lifecycle、Compose、ExifInterface 1.4.2、DataStore Preferences 1.3.0、WorkManager 2.11.2，JetBrains Compose Multiplatform、Kotlin、Coroutines、Serialization（Apache-2.0）；JUnit 4.13.2（EPL-1.0，仅测试）。Android 平台 SQLite，无新数据库驱动。同步工具使用 Python 标准库、Git 与 GitHub CLI，不将这些工具打包。Actions 使用固定提交的 checkout 和 cache/restore（MIT）。

## 复核办法

```sh
git diff 6.0.2 HEAD -- gradle/libs.versions.toml pro/engine/build.gradle.kts pro/api/build.gradle.kts pro/app/build.gradle.kts
./gradlew :pro:engine:dependencies --configuration debugRuntimeClasspath
./gradlew :app:androidApp:dependencies --configuration arm64-v8aNoMLDebugRuntimeClasspath
```

上述表格记录新直接引用，不等于所有 ABI/开关组合的完整已解析图。同步门槛对新增依赖声明、锁文件、构建脚本、许可文件和第三方清单变更要求人工复核，不能把未变的版本号当作对未来远程 POM 的批准。上游已有原生库仍按各自许可分发。
