# DiPlay 8600 下载与校验

[安装与连接](INSTALL.md) · [让 AI 安装](AI-INSTALL.md) · [保留数据更新](AI-UPDATE.md) · [更新日志](../CHANGELOG.md) · [全部发布](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases)

仅适用于 2019 款星越 8600，固件 `06.03.08600.H53.00060`。安装前先核对本车的版本、签名和认证方式。

## 1.2.0.59 正式版

[下载 DiPlay-8600-v1.2.0.apk](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/download/v1.2.0/DiPlay-8600-v1.2.0.apk) · [SHA256SUMS.txt](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/download/v1.2.0/SHA256SUMS.txt) · [GitHub Release](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v1.2.0) · [详细说明](RELEASE-59-20261212.md)

[GitHub Latest](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/latest) 为 **1.2.0.59**。末段 `59` 是 Android 版本码。为保留现有下载链接和签名，沿用原标签 `v1.2.0` 和原 APK，应用内显示 `1.2.26-AUDIO`。

- [2026 年 11 月的旧包](ROLLBACK-1.2-20261127.md)也曾使用“1.2”这个名称，版本码为 **32**。本次正式版为 **59**，请按版本码和 SHA-256 区分。
- 已经安装 59 且文件哈希一致，无需重装。版本码相同但哈希不同，先核实来源。
- 现有 v1.1.0（30）或 54 与目标同包同签时，可保留数据直接升级。先留存可用 APK 和设置。更高版本请勿自动降级。
- 59 已通过[车主试车](GEELY-8600-STATUS.md)。手机播放抖音时仍有声音偏晚的反馈，冷启动重试和长期稳定性待复测。

## 如何核验

1. GitHub 发布页的 **Assets** 中，选择 `.apk` 和对应的 `SHA256SUMS.txt`。`Source code` 压缩包供开发使用。按版本码核对下方摘要。历史版本用对应发布记录中的校验值。
2. 用 PowerShell 执行 `Get-FileHash -Algorithm SHA256 -LiteralPath .\文件名.apk`，将文件名换成实际值。逐位比对完整摘要。
3. 核对应用包名 `com.shihab.diplay.repair1.geely8600` 和签名证书。API 18 需要 v1 签名。详见 [AI 验包流程](AI-INSTALL.md)。若包名、大小、哈希或签名不符，停止安装。

| 版本码 | 文件大小（字节） | APK SHA-256 |
| ---: | ---: | --- |
| 59 | 4,772,300 | `81add48194d850f58c224b47e0264dfd6871f3ef10f90b11488e064b73252618` |
| 30 | 4,023,514 | `14d4ca1f228ebf1de163154aa5df5f89e741a7fbb36eb9ad695800aa4c1b9939` |

两个版本的签名证书 SHA-256 均为 `f2ea4c3ab5186fc4aa783c8f09c5a52a32f9fda8c4537283ca8d495e3f6c6d79`。证书摘要用于确认签名者，文件摘要用于区分具体 APK。两款公开包都不含独立 CarPlay 认证材料。已有认证和配对请保留应用数据，首次安装先确认认证方式。

<a id="test-61"></a>

## 1.2.1.61 车测包 · 待实车验证

仅供指定测试。正式版和最近实装仍为 1.2.0.59。请勿根据主分支构建号自动升级或降级。

- [临时下载 APK](https://meice-test.oss-cn-shanghai.aliyuncs.com/geely/apk/DiPlay-8600-v1.2.1.61-20261212-ce83ef65c5d3.apk) · [构建源码 cb49b9d](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/commit/cb49b9d8ebf24d4ee5c8808af6a0a53676e42abf) · [车测清单](TESTING.md#test-61)
- 版本名 `1.2.1.61`，版本码 `61`，4,774,443 字节。包名与签名证书均与 59 一致，支持保留数据覆盖升级。
- APK SHA-256 为 `ce83ef65c5d3225000fd9035389a92d177812561cc4080087caf5e11dcf6995e`。2026 年 12 月 12 日匿名完整下载校验通过。

<a id="archive"></a>

## 历史版本

<details>
<summary>查找旧包、装车记录和已失效的下载</summary>

以下为 2026-12-12 的核验结果。临时镜像可能失效。只有需要复核旧版本时才使用，回退前先看[数据保留与恢复](AI-UPDATE.md)。

| 版本 | 下载状态 | 用途 |
| --- | --- | --- |
| [58 · GLASS](RELEASE-58-20261212.md) | 仅本地构建 | 玻璃材质对照 |
| [57 · WAKE](RELEASE-57-20261212.md) | [临时镜像](https://meice-test.oss-cn-shanghai.aliyuncs.com/geely/apk/DiPlay-8600-57-WAKE-20261212-b558a6b28307.apk) | 无线恢复对照 |
| [56 · PARALLEL](RELEASE-56-20261212.md) | [临时镜像](https://meice-test.oss-cn-shanghai.aliyuncs.com/geely/apk/DiPlay-8600-56-PARALLEL-20261212-d9c1fd006b5b.apk) | 并行连接对照 |
| [55 · CONNECTTIME](RELEASE-55-20261211.md) | 原链接返回 404 | 无独立源码提交 |
| [54 · WIFISTART](RELEASE-54-20261210.md) | [临时镜像](https://meice-test.oss-cn-shanghai.aliyuncs.com/geely/apk/DiPlay-8600-54-WIFISTART-20261210-0368f045616d.apk) | 12 月 11 日装车 |
| [53](RELEASE-53-20261210.md)、[52](RELEASE-52-20261209.md) | 原链接返回 404 | 连接和播放对照 |
| [v1.1.0 · 30](RELEASE-1.1-20261118.md) | [GitHub Release](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v1.1.0) | 前一正式版，无线自动连接与音频诊断 |
| [v1.0.0 · 29](RELEASE-1.0-20261113.md) | [GitHub Release](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v1.0.0) | 与[同日 Wi-Fi 预发布](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v2026.11.13-wifi-bluetooth-only)文件哈希相同 |
| [USB A 基线 · 29](USB-HOST-CDP-ACCEPTANCE-20261108.md) | [GitHub Release](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v2026.11.12-usb-stable-a) | 与 v1.0.0 的版本码相同，文件不同 |

[USB 流畅度测试](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v0.2.10-geely8600-smoothness-milestone-20261104) · [USB3-B](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v0.2.10-geely8600-usb3-b-output1-20261029) · [USB1](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v0.2.10-geely8600-usb1)

</details>

## 可选的导航兼容服务

[导航兼容服务 1.0](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/navigation-bridge-v1.0-20261103) 使用独立包名 `com.geely.navigationbridge`。仅在原车高德已移除、日志证实讯飞反复绑定相关服务时，按[排障指南](AI-TROUBLESHOOTING.md)评估。正常安装 DiPlay 时跳过。
