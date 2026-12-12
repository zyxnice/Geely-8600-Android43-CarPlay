# DiPlay 8600 更新日志

[下载与校验](docs/DOWNLOADS.md) · [GitHub Releases](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases) · [实车记录](docs/GEELY-8600-STATUS.md)

[四段版本号](docs/RELEASING.md)的最后一段为 Android `versionCode`。历史包沿用各自原名和标签。以下日期为交付日期，装车时间另列。

## [1.2.1.61 车测包](docs/DOWNLOADS.md#test-61) · 2026-12-12

- 连接页在同一次尝试中保留已完成的步骤。手机图示保持静止，只有当前步骤转动。首页保留配对和授权提示，协议细节可在诊断说明中查看。
- 排队时显示“等待重试”。真正开始新一轮连接后才显示“正在重新连接”和尝试次数。
- 保留 59 的玻璃材质、连接和音频处理逻辑。主机回归 1,723 项通过、49 项跳过，Lint 零错误、6 项既有警告。尚未装车，实际连接耗时待复测。

## [1.2.0.59](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v1.2.0) · 2026-12-12

[构建 59](docs/RELEASE-59-20261212.md) 的原标签为 `v1.2.0`，应用内显示 `1.2.26-AUDIO`。同一份 APK 无需重装。

- 相较 1.1，首页增加石墨与玻璃外观，支持在原页选机和重试。诊断增加连接分段计时和空间预算。
- 无线连接并行准备热点和服务，调整 mDNS 探测及握手时机，防止旧会话干扰新连接。
- 调整 H53 无线 AAC 起播策略。解码器输入槽暂时不足时先取出可用输出，再重试当前包一次。
- 统一播放位置反馈的采样时刻。保留 300 ms 默认音乐设置与 520 ms 音轨容量。
- 通过主机测试、API 18 模拟器对照及[车主试车](docs/GEELY-8600-STATUS.md)。手机播放抖音时仍有声音偏晚的反馈。整机冷启动重试和长期稳定性待复测。

### 1.2 开发记录 · 52 至 58

| 日期 | 版本 | 主要变化和验证进展 |
| --- | --- | --- |
| 2026-12-12 | [58 · GLASS](docs/RELEASE-58-20261212.md) | 预生成标准尺寸的玻璃材质，减少首次进入首页时的计算。仅有本地构建。 |
| 2026-12-12 | [57 · WAKE](docs/RELEASE-57-20261212.md) | 缩短握手排队，防止旧连接干扰新会话，记录断开后的恢复耗时。 |
| 2026-12-12 | [56 · PARALLEL](docs/RELEASE-56-20261212.md) | 并行准备热点、服务与设备信息，修正画面计时和日志轮转。 |
| 2026-12-11 | [55 · CONNECTTIME](docs/RELEASE-55-20261211.md) | 增加分段计时和蓝牙轮询对照。没有独立的源码提交。 |
| 2026-12-10 | [54 · WIFISTART](docs/RELEASE-54-20261210.md) | 缩短 mDNS 首次探测等待。12 月 11 日装车，有会话反馈记录，完整耗时待测。 |
| 2026-12-10 | [53 · WIFILINK-AVDIAG](docs/RELEASE-53-20261210.md) | 减少建链和断开时的额外等待，增加音频时间线日志。 |
| 2026-12-09 | [52 · NATIVEFIX](docs/RELEASE-52-20261209.md) | 调整播放位置、画面调度和取证写入。12 月 10 日实测无线画面、音乐、触控和地图拖动正常，手机播放抖音时车内声音仍滞后。 |

### 界面、热点与诊断

- 12 月 8 至 9 日 · [51 的性能改动](docs/CHANGES-20261209.md)减少模糊处理内存和日志开销。[47 至 49](docs/CHANGES-20261208.md)加入原厂热点维护。5 GHz 开机记录与 App 内写入验收分开，详见[原厂热点实测](docs/H53-STOCK-FIVEGHZ-20261208.md)。
- 12 月 4 至 8 日 · [原生界面](docs/APPLE-NATIVE-UI-20261207.md)提供石墨与玻璃外观。[45 的诊断功能](docs/FORENSICS-45-20261205.md)增加统一空间预算和连接取证。
- 11 月 30 日至 12 月 1 日 · [44](docs/AUTO-CONNECT-44-20261201.md)恢复保存的自动连接和选机设置。[43](docs/RELEASE-43-20261130.md)记录首页与交互验收。

## 历史正式版

### [v1.1.0](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v1.1.0) · 2026-11-18

[30 · 1.1.0-H53-LOG](docs/RELEASE-1.1-20261118.md) 支持读取原车热点、自动连接已选手机，增加无线音频播放与反馈诊断。保留已保存的关闭选择。

### [v1.0.0](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v1.0.0) · 2026-11-13

[29 · 0.2.10-H53-USB3-B](docs/RELEASE-1.0-20261113.md) 记录 USB 与无线连接确认。与同日 Wi-Fi 蓝牙隔离预发布的 APK 哈希一致，已有相同文件无需重装。

## 更早的记录

[USB A 基线](docs/USB-HOST-CDP-ACCEPTANCE-20261108.md) · [USB 流畅度里程碑](docs/USB-SMOOTHNESS-MILESTONE-20261104.md) · [上游变更日志](docs/UPSTREAM-CHANGELOG.md) · [博瑞 H52 版本历史](VERSION-HISTORY.md)
