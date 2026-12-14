# 文档导航

[返回首页](../README.md) · [下载与校验](DOWNLOADS.md) · [更新日志](../CHANGELOG.md) · [实车状态](GEELY-8600-STATUS.md)

## 车主

| 我想做什么 | 从这里开始 |
| --- | --- |
| 核对车型、系统和固件 | [兼容范围](COMPATIBILITY.md) |
| 核对正式版、历史版本和车上版本 | [选择并校验 APK](DOWNLOADS.md) |
| 自己安装、连 USB 或 Wi-Fi | [安装与连接](INSTALL.md) |
| 让 AI 协助 | [两行提示词](../README.md#让-ai-帮你安装) · [首次接入与 ADB](AI-INSTALL.md) · [保留数据更新](AI-UPDATE.md) |
| 排查延迟、断连或 CPU 占用 | [AI 排障](AI-TROUBLESHOOTING.md) · [移除原车应用后的服务调用](OEM-APP-REMOVAL.md) |

## 开发与发布

- [构建与验包](BUILD.md) · [车测清单](TESTING.md) · [四段版本号与发布流程](RELEASING.md) · [认证与签名](../SECURITY.md)
- [版本变更](../CHANGELOG.md)按版本串联各次交付。[实车状态](GEELY-8600-STATUS.md)单独记录安装、车主反馈与未通过项。
- [1.6.1.68 正式版](RELEASE-68-20261214.md) · [实车验证](GEELY-8600-STATUS.md) · [方向盘按键](AI-TROUBLESHOOTING.md#steering) · [诊断与隐私](PRIVACY.md)
- [开机热点](adr/ADR-0023-geely-boot-hotspot.md) · [导航报告](adr/ADR-0024-navigation-report-autosave.md) · [滚轮输入](adr/ADR-0025-geely-wheel-input.md)
- [1.2.1.61 历史车测包](DOWNLOADS.md#test-61) · [连接进度复测](TESTING.md#test-61)
- [1.2.0.59 历史正式版](RELEASE-59-20261212.md) · [历史正式版 1.1](RELEASE-1.1-20261118.md)

## 功能说明

- [最新原生 UI](APPLE-NATIVE-UI-20261207.md)：简洁/玻璃两种外观，首页与设置的实现。
- [App 原厂热点维护](H53-APP-STOCK-HOTSPOT-47.md)：47～49 的实现、状态读取、显式启用/恢复及限制。
- [原厂 5GHz 实装记录](H53-STOCK-FIVEGHZ-20261208.md)：指定固件上的持久方案、4G 验证和恢复方式。
- [无人值守取证](FORENSICS-45-20261205.md)：空间预算、取证范围和发版门禁。
- [HUD 说明](GEELY-8600-HUD.md)：现行的直接输出方式；文档下半部分是历史。
- [USB 验收清单](GEELY-8600-USB-ACCEPTANCE-CHECKLIST.md)保留原来的暂定标准和未测项。[无线连接与音频](TESTING.md)按版本单独验证。

## 历史记录与决策

11 月的[“原始 1.2”回退记录](ROLLBACK-1.2-20261127.md)对应版本码 32。12 月的 [1.2.0.59 正式版](RELEASE-59-20261212.md)为 59。旧版[Wi-Fi 蓝牙隔离记录](WIFI-CONNECTION-STATUS.md)对应 1.0。

文件名带日期的 USB、VPN、媒体、音频和 HUD 试验文档，是对应候选版本当时的证据快照。其中的实现可能还在代码里，但当时的安装状态、故障结论和“明天验证”之类的安排不延续到今天。

[音频定向回退](AUDIO-MIX-ROLLBACK-20261102.md)里的媒体 23／导航 11 配置，当前源码仍然保留；文中关于实际音量的反馈对应的是当时已装的基线版本。

`aegis/work/` 和 `aegis/plans/` 保存当时的计划、限制和执行记录，它们不授权后续的车辆操作，也不是最新版本的入口。

`adr/` 记录各项决策的来龙去脉。[HUD 独占候选](HUD-EXCLUSIVE-20261103.md)和 [ADR-0010](adr/ADR-0010-hud-exclusive-navigation.md) 已于 2026-11-04 撤回；固定接收端的约束仍见 [ADR-0002](adr/ADR-0002-geely-navigation-observation.md)；[ADR-0008](adr/ADR-0008-navigation-mix-focus.md) 的混音调整已撤销。

`geely-android43/`、`UPSTREAM-*`、[上游变更日志](UPSTREAM-CHANGELOG.md)和[博瑞 H52 版本历史](../VERSION-HISTORY.md)保留的是来源背景，不代表 8600 的现有功能。

## 2026-11-03 的文档整理

那次检查覆盖了项目入口、安装／构建／测试／兼容说明、USB 与 HUD 记录、相关 ADR、问题反馈模板、网站内容源和继承资料的历史标记，共更新 46 个文件，给 28 份旧计划／记录加了历史提示，另外修复了一处指向未归档计划的链接。继承的 H52 和上游资料本来就标明了历史范围，保持原意。

改完后本地文档链接、网站生成一致性、公开源码检查和 Git 差异检查都通过了。历史上的原始步骤和日志没有改写成成功结论。那次没有改应用代码或安装包，也没有操作车机；网站生成文件更新了，不等于确认过 GitHub Pages 已经在线部署。
