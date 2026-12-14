# DiPlay 8600 · 吉利星越 CarPlay

在 **2019 款吉利星越原厂 8600 车机**上使用有线或无线 CarPlay，支持音乐与导航音频、HUD 导航和连接诊断。

[下载与校验](docs/DOWNLOADS.md) · [安装与连接](docs/INSTALL.md) · [更新日志](CHANGELOG.md) · [文档](docs/README.md) · [反馈问题](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/issues)

## [下载 1.6.1.68 正式版](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v1.6.1.68)

[下载 APK](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/download/v1.6.1.68/DiPlay-8600-v1.6.1.68.apk) · [SHA256SUMS.txt](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/download/v1.6.1.68/SHA256SUMS.txt) · [更新说明](docs/RELEASE-68-20261214.md) · [历史版本](docs/DOWNLOADS.md#archive)

| 版本 | 说明 |
| --- | --- |
| **正式版 · 1.6.1.68** | 版本码 68。已安装同一份 68 车测包的车主无需重装。 |
| [实车验证 · 68](docs/GEELY-8600-STATUS.md) | 2026 年 12 月 14 日从 67 保留数据升级。先停止原厂电台再回 CarPlay，无需重启即可切歌。 |

**方向盘操作**　CarPlay 全屏播放时，向内短按右侧音量滚轮可暂停或恢复，上下拨动仍调音量。仪表菜单内保留原厂确认操作。[查看按键说明](docs/AI-TROUBLESHOOTING.md#steering)

原厂热点模式默认尝试随开机开启热点，可在「连接与启动」关闭。导航结束时会尝试在车机本地保存[诊断摘要](docs/PRIVACY.md)。此前反馈的视频声音偏晚仍待复测。

> 先核对车机 **GEELY NL5QJ / C3ALFUS**、固件 `06.03.08600.H53.00060`、Android 4.3（API 18）。首次安装需确认可用的 CarPlay 认证方式。更新请保留应用数据，避免丢失认证和配对。

## 让 AI 帮你安装

停车后把下面两行发给能读网页的 AI。它可以引导你打开 ADB、选包、安装和检查后台重试。要直接操作车机，助手还需要能使用已获授权的电脑终端。

```text
帮我安装或更新星越 8600 的 DiPlay CarPlay，并检查后台重试。
https://raw.githubusercontent.com/zyxnice/Geely-8600-Android43-CarPlay/main/docs/AI-INSTALL.md
```

[首次安装](docs/AI-INSTALL.md) · [保留数据更新](docs/AI-UPDATE.md) · [只查故障](docs/AI-TROUBLESHOOTING.md)

## 自己安装

1. 在[下载页](docs/DOWNLOADS.md)选定版本，核对包名、SHA-256 和签名。在 GitHub 的 **Assets** 里选择 `.apk`。
2. 按[安装指南](docs/INSTALL.md)安装或覆盖更新。正常安装无需卸载原车应用、清数据或改动热点频段。
3. 有线使用数据线连接已解锁的 iPhone。无线先完成蓝牙配对，在首页选择 Wi-Fi 和目标手机。连接后检查画面、音乐和触控。

## 实车截图

51 版，2026-12-09。点击图片可查看原图。

| 玻璃首页 | 石墨首页 |
| --- | --- |
| ![玻璃模式下的无线 CarPlay 已连接首页](docs/images/2026-12-09/home-glass.png) | ![石墨简洁模式下的无线 CarPlay 已连接首页](docs/images/2026-12-09/home-graphite.png) |

| 高级设置 | 无线 CarPlay |
| --- | --- |
| ![高级设置中的流畅度与解密选项](docs/images/2026-12-09/settings-performance.png) | ![无线 CarPlay 实际投影的应用列表](docs/images/2026-12-09/carplay-apps.png) |

## 开发与反馈

[兼容范围](docs/COMPATIBILITY.md) · [本地构建](docs/BUILD.md) · [实车验证](docs/TESTING.md) · [版本规则与发布流程](docs/RELEASING.md) · [所有 Releases](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases)

[提交问题](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/issues/new/choose)时请附完整固件号、应用版本、iPhone 型号、iOS 版本、连接方式及复现时间。上传日志前请移除凭据、设备标识和配对信息。

## 来源与许可

基于 [DiPlay](https://github.com/shihabal3amri/DiPlay) 和 [吉利 Android 4.3 适配](https://github.com/xikai6282/DiPlay-Geely-Android43) 独立维护。遵循 [GPL-3.0](LICENSE) 和[第三方许可](docs/THIRD_PARTY_NOTICES.md)。

本项目与 Apple、吉利无官方关联，未获 Apple CarPlay 认证。详见[认证与签名说明](SECURITY.md)。
