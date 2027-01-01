<h1 align="center">Refra Pro</h1>

<p align="center">A local-first Android gallery with opt-in media compression and WebDAV upload controls.<br>以本地处理为主的 Android 相册：手动压缩图片和视频，按需限制 WebDAV 上传。</p>

<p align="center">
  <a href="https://github.com/AnnaofArendelle/Refra-Pro/actions/workflows/refra-pro-release.yml"><img src="https://github.com/AnnaofArendelle/Refra-Pro/actions/workflows/refra-pro-release.yml/badge.svg?branch=refra-pro" alt="Android build"></a>
  <a href="https://github.com/AnnaofArendelle/Refra-Pro/releases"><img src="https://img.shields.io/badge/GitHub-Releases-24292f?logo=github" alt="Releases"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache--2.0-blue.svg" alt="Apache 2.0"></a>
</p>

<p align="center"><a href="#get-started">Get started</a> · <a href="#中文快速开始">中文快速开始</a> · <a href="#build-and-contribute">Build &amp; contribute</a> · <a href="#credits">Credits</a></p>

> **Independent, unofficial fork.** Refra Pro is based on [ReFra 6.0.2](https://github.com/IacobIonut01/ReFra/tree/6.0.2). It uses its own package ID (`app.refrapro`) and signing identity, and can be installed alongside ReFra. It is not distributed by the ReFra maintainers.

## What’s different?

| Feature | Refra Pro |
|---|---|
| **Manual compression** | Select albums or individual media, or use Android’s share sheet. Images and videos are processed on-device. |
| **Keep originals by default** | Compressed copies go to `Pictures/Refra Pro/` or `Movies/Refra Pro/`. Tune quality, image format and EXIF handling, and review results in optimization history. |
| **WebDAV upload controls** | With the gate on, only media under the configured size threshold or matching a verified compression record may upload to WebDAV, Nextcloud or ownCloud. See skipped items by account. |
| **Eligibility badges and language** | Optionally mark eligible items in the timeline. Choose English or Simplified Chinese in the app. |

All Pro features are **off by default**. The gate does not alter downloads, retroactively remove remote files, or change ReFra’s byte-verified FreeUpSpace criteria. If you turn the gate off, uploads return to upstream behavior and can include originals.

## Get started

- **Install:** use a signed APK from [GitHub Releases](https://github.com/AnnaofArendelle/Refra-Pro/releases) when one is available. The standard build targets ARM64 devices on Android 10 or newer. Actions artifacts marked `unsigned` are for developers and cannot be installed as downloaded. The debug package is separate (`app.refrapro.debug`).
- **Compress:** open **Settings → Refra Pro**, enable Pro, choose a language and enable manual compression. Select a few test files. Confirm the output album and verify your originals are unchanged.
- **Try WebDAV:** enable the upload gate before enabling backup on a test account. Compare a larger uncompressed file, a small file and a verified compressed copy. Use the [device and two-account WebDAV checklist](docs/refra-pro/device-smoke.md) before connecting production backups.

## 中文快速开始

1. 从 [GitHub Releases](https://github.com/AnnaofArendelle/Refra-Pro/releases) 获取已签名的 APK（如已有发布）。Actions 中标为 `unsigned` 的 APK 未签名，不能直接安装。
2. 打开 **设置 → Refra Pro**，选简体中文，再按需启用手动压缩、时间线徽标和 WebDAV 门禁。默认保留原件，产物保存到独立相册。
3. 首次使用 WebDAV 请先连接测试账户。默认免压缩阈值：图片 **2 MiB**、视频 **20 MiB**，可分别调整。关闭门禁或总开关会恢复上游的上传行为。
4. 按照[真机验收指南](docs/refra-pro/device-smoke.md)核对原件、拍摄时间、方向、EXIF、失败原因和多账户行为。

## Build and contribute

Requirements: x86-64 Linux, JDK 21, Android SDK 37.2, NDK `29.0.14206865` and CMake `3.31.6`. Use the Gradle wrapper and accept the required SDK licenses. Do not commit signing keys, local configuration or sample media containing personal data.

```sh
./gradlew :pro:engine:testDebugUnitTest :pro:app:testDebugUnitTest
python3 -B -m unittest discover -s scripts/refra-pro/tests -v
./gradlew :app:androidApp:assembleArm64-v8aNoMLDebug
```

| Documentation | What it covers |
|---|---|
| [Upstream changes](docs/upstream-changes.md) | Fork modules, integration hooks and exact diffs |
| [Upstream sync](docs/refra-pro/sync.md) | Stable tags, validation, conflicts and how to resume |
| [Signing and releases](docs/refra-pro/release.md) | Maintainer setup, signing, release gates and rollback |
| [Dependencies and licenses](docs/refra-pro/dependencies.md) | Pinned sources and third-party attribution |

Use [Issues](https://github.com/AnnaofArendelle/Refra-Pro/issues) for fork-specific bugs. Include the Refra Pro version, Android version, device model, reproduction steps and sanitized logs. Never attach WebDAV credentials, signing material or private media. Keep pull requests scoped; for changes to media writes or uploads, include regression tests and failure cases.

## Credits

- [ReFra](https://github.com/IacobIonut01/ReFra) by IacobIonut01 and contributors — the gallery, editor, backup and sync foundation.
- Based on [Photo Compressor](https://github.com/imabhinavdev/photo-compressor) by Abhinav Singh — the image and video compression engine.

[Apache License 2.0](LICENSE) · [Photo Compressor license](licenses/photo-compressor-LICENSE.txt) · [Photo Compressor NOTICE](pro/engine/src/main/assets/refra-pro/NOTICE)
