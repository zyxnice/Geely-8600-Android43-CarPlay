# DiPlay · 吉利星越 2019 款 8600 车机专用

DiPlay 让星越 2019 款原厂 8600 车机（Android 4.3 / API18）使用 USB 或无线 CarPlay，并提供连接管理、音乐与导航音频、HUD 导航和故障诊断。

只适用于这一种车机：GEELY NL5QJ，BOARD `C3ALFUS`，固件 `06.03.08600.H53.00060`。其他固件没有做过兼容验收；博瑞 H52、BYD 和通用 Android 设备不在支持范围内。应用包名为 `com.shihab.diplay.repair1.geely8600`。

## 现在的情况

2026-12-09 实机读回的版本为 **51 / `1.2.18-PERF`**。本次首页显示无线 CarPlay 已连接，并采到了实际投影的应用列表，见下方实机截图。这确认了本次界面与投影状态；长期稳定性、实际帧率、连接耗时、音画同步和 USB 稳定性仍需单独验收，51 仍是测试版。

12 月 8 日的 **49 / `1.2.16-STOCK5G`**（业务源码 `c84ec54`）曾读到“5GHz 已生效，主信道149 · 40MHz”，但当时用户反馈 CarPlay 尚未连上，随后调试通道离线，原因未查清。本次 51 的截图不能倒推为 49 已通过连接验收。

47 那一轮用户确认过画面、声音和触控正常；原厂持久 5GHz 方案此前也在重启后验证过音画触控和 4G 上网。这些都是更早的结果，不能拿来证明 49 能连上。原来偶发的无线断联是什么原因、长期是否稳定，也都还没有证明。

App 里的热点写入/恢复、写入后重启及失败回退、原生确认框的取消和 Back 键仍未完成实车验收。本次 51 热点页在进入及一次只读刷新后均显示“暂时无法确认系统状态”；不能据此确认实际频段，也不能把旧的 149/40MHz 结果当成本次读回。本次采图没有写热点配置或重启车机。

49 及更早版本的记录见[状态记录](docs/GEELY-8600-STATUS.md)和[12 月 8 日变更记录](docs/CHANGES-20261208.md)。

## 下载与安装

历史测试包 49（与下方 51 的截图版本不同）：[DiPlay-8600-49-STOCK5G-20261208-4d2de0e4767b.apk](https://meice-test.oss-cn-shanghai.aliyuncs.com/geely/apk/DiPlay-8600-49-STOCK5G-20261208-4d2de0e4767b.apk)，6,616,668 字节，SHA-256：

```text
4d2de0e4767bd21c40bcac43d71c9cea8dcefa516fec582749e83a3a44a47338
```

只能覆盖安装到包名和签名都相同的已有 DiPlay 上，这样认证身份和设置会保留下来。不要为了绕过签名冲突或降级限制先卸载应用。公开的测试包不含独立认证资产、原厂固件或签名私钥。安装前的检查、回退方法和 HUD 设置见[安装说明](docs/INSTALL.md)。

## 怎么用

首页选 USB 或 Wi-Fi，无线方式再选已配对的 iPhone，界面会显示连接实际进行到哪一步，可以重试或取消。正在连接时要先取消或断开，才能换连接方式。

设置分五类：

- **连接与启动**：自动连接沿用已保存的开关、连接方式和手机；取消、返回或重复启动时不会强行重连。这里还有“原厂热点”，见下文。
- **显示**：画面参数、实时帧率，以及外观。默认是石墨色的简洁模式，关掉后改用玻璃材质；从投影返回时会恢复所选外观。
- **声音**：沿用原有的媒体/导航音频路由。改了需要重连的参数时，按界面提示操作。
- **HUD 导航**：沿用原厂接收协议和已有输出。11 月试过的 HUD 独占方案已经撤回。
- **高级与诊断**：诊断报告入口，以及无人值守取证。取证会记录连接控制阶段、线程/队列、TCP 信息和目标连接的报头；各层是否真的采到数据，要看现场的能力表。

### 原厂热点与 5GHz

5GHz 使用指定固件上的原厂持久配置方案，此前已记录过开机直接工作在 149 信道 / 40MHz；本次 51 的实际频段未重新确认。**App 在连接过程中不主动切频**。早先“App 在连接前切频”的试验已经撤回，仓库里留下的旧 CSA 脚本也不是当前 App 连接时会调用的入口。

“连接与启动→原厂热点”进入和刷新时只读取状态，分别显示写入的配置和实际射频。只有在本车版本、备份、权限和锁等条件都核对通过时，才会出现“永久启用 5GHz”或“恢复原厂 2.4GHz”。写入前要在停车状态下确认，之后可能重启车机。

Wi-Fi 的 5GHz 和 4G SIM 上网是两条链路，维护功能不改 SIM 的 4G 模式、路由或 DNS。卸载 App 不会撤销原厂持久 5GHz 配置。实现细节和限制见 [App 热点维护](docs/H53-APP-STOCK-HOTSPOT-47.md)，原厂方案本身见[原厂 5GHz 记录](docs/H53-STOCK-FIVEGHZ-20261208.md)。

### 取证占用的空间

取证组件默认总预算 256MiB，硬上限 3,000,000,000 字节，默认至少保留 512MiB 空闲空间。这个限额只管取证组件自己，不限制整个车机或其他应用的日志。原有日志的含义没有改；还没拿到的证据不会被当成根因。见[取证说明](docs/FORENSICS-45-20261205.md)。

## 构建

49 必须带仓库里的固定版本脚本构建：

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script scripts/geely-stock-hotspot-49.init.gradle --console=plain
```

49 交付前在 Windows 上完整构建过，单元测试、WSL root 平台测试、独立代码审查和 APK 验包都已通过，具体数字和中途出现过的失败见[变更记录](docs/CHANGES-20261208.md)。环境变量、验包步骤和旧版本的构建方式见[构建说明](docs/BUILD.md)，实车测试项见[车测清单](docs/TESTING.md)，全部文档见[文档导航](docs/README.md)。

## 实机截图

以下 4 张均为 **2026-12-09** 从本车采集的 **51 / `1.2.18-PERF`** 原始 PNG，分辨率 **1920×720**，未经裁剪或重绘；地图位置、联系人和消息正文未选入。



![玻璃模式下的无线 CarPlay 已连接首页](docs/images/2026-12-09/home-glass.png)



![石墨简洁模式下的无线 CarPlay 已连接首页](docs/images/2026-12-09/home-graphite.png)



![高级设置中的流畅度与解密选项](docs/images/2026-12-09/settings-performance.png)



![无线 CarPlay 实际投影的应用列表](docs/images/2026-12-09/carplay-apps.png)

## 历史版本与来源

[43 界面验收](docs/RELEASE-43-20261130.md) · [44 自动连接](docs/AUTO-CONNECT-44-20261201.md) · [原生 UI 实现](docs/APPLE-NATIVE-UI-20261207.md) · [1.1 发布](docs/RELEASE-1.1-20261118.md) · [1.0 发布](docs/RELEASE-1.0-20261113.md) · [USB A 基线](docs/USB-HOST-CDP-ACCEPTANCE-20261108.md)

近期各版本的改动：

- 44（12-01）：首页常驻，恢复保存的自动连接和所选手机。实车有过自动连上并提交 MAIN 首帧的记录，整机冷启动还没验证。
- 45（12-04～05）：加入无人值守取证、统一的空间预算、固定的 API18 helper、只抓目标连接报头的抓包，以及可在 Windows 上运行的检查。
- 最新 UI（12-07～08）：集成批准的原生 Apple 风格首页和设置，修了材质生命周期、诊断面板和大字显示问题，加入默认的石墨简洁模式，也保留玻璃模式。
- 原厂 5GHz（12-08）：已有原厂开机直接使用 149/40MHz、用户确认音画触控正常的实车记录，但这不说明原来的偶发断联已经修好。
- 47～49（12-08）：在最新 UI 中加入永久热点维护，修了私有 Dalvik 缓存初始化和旧 BusyBox/shell 兼容问题；权限、锁、写前挂载核验和恢复机制都保留。

历史候选、H52 和上游资料都按各自的日期和背景理解，不代表当前版本的验收结论。

反馈问题请到[本仓库 Issues](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/issues)，写明固件号、APK 版本、iPhone 型号和 iOS 版本、连接方式以及出问题的时间。

代码来自 [shihabal3amri/DiPlay](https://github.com/shihabal3amri/DiPlay) 和 [xikai6282/DiPlay-Geely-Android43](https://github.com/xikai6282/DiPlay-Geely-Android43)，遵循 [GPL-3.0](LICENSE) 和[第三方许可](docs/THIRD_PARTY_NOTICES.md)。本项目不是 Apple 或吉利的官方产品，也没有获得 Apple CarPlay 认证；认证与签名的边界见 [SECURITY.md](SECURITY.md)。
