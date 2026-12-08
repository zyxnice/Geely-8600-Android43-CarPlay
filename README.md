# DiPlay · 吉利星越 2019 款 8600 车机专用

在原厂 Android 4.3 / API18 车机上使用 USB 或无线 CarPlay，提供连接管理、音乐与导航音频、HUD 导航及故障诊断。

**2026-12-08 当前实装测试版：49 / `1.2.16-STOCK5G`，业务源码 `c84ec54`。** 已保留数据覆盖安装，原生设置页读到了“5GHz 已生效，主信道149 · 40MHz”。**本轮用户反馈 CarPlay 尚未连接，49 的连接验收未通过**；随后 ConnectBot 反向通道断开，原因尚待恢复现场日志后排查。请勿将此包当作已全面验收的正式版。

[当前状态与已知问题](docs/GEELY-8600-STATUS.md) · [最近调整汇总](docs/CHANGES-20261208.md) · [测试包49](https://meice-test.oss-cn-shanghai.aliyuncs.com/geely/apk/DiPlay-8600-49-STOCK5G-20261208-4d2de0e4767b.apk) · [安装说明](docs/INSTALL.md) · [构建说明](docs/BUILD.md)

## 适用范围

| 项目 | 范围 |
| --- | --- |
| 车型 / 车机 | 吉利星越2019款 / 原厂8600 |
| 已核验平台 | GEELY NL5QJ，BOARD `C3ALFUS`，Android4.3 / API18 |
| 已核验固件 | `06.03.08600.H53.00060` |
| 应用包名 | `com.shihab.diplay.repair1.geely8600` |
| 其他车型 / 固件 | 未据此完成兼容验收；H52、BYD及通用Android不在支持范围 |

## 主要功能

| 功能 | 使用入口与说明 |
| --- | --- |
| USB / Wi-Fi CarPlay | 首页选择连接方式、已配对iPhone，查看实际连接阶段、重试或取消。连接忙态先取消/断开再换方式。 |
| 自动连接 | 设置→连接与启动；沿用保存的开关、连接方式和手机。取消、返回及重复启动不强制重连。 |
| 最新原生界面 | 顶部连接/设置、侧栏分类和分组设置；简洁模式默认开启，关闭后使用玻璃材质。设置→显示切换，返回投影后恢复选择。 |
| 画面与音频 | 显示设置提供画面参数和实时帧率；声音设置沿用原有媒体/导航路由。修改需重连的参数时按实际提示操作。 |
| HUD 导航 | 设置→HUD导航；沿用原厂接收协议和已有输出，不启用已撤回的HUD独占方案。 |
| 无人值守取证 | 设置→高级与诊断保留报告入口；诊断组件增加控制阶段、线程/队列、TCP信息及目标连接报头证据，能力须按现场核验。 |
| 原厂热点维护 | 设置→连接与启动→原厂热点；只读刷新实际配置和射频，按能力提供永久启用5GHz或恢复原厂2.4GHz。写入需停车确认，可能重启车机。 |

原厂5GHz采用指定固件的持久配置方案，**连接过程中不反复切频**；此前App连接前切频试验已撤回。Wi-Fi的5GHz与4G SIM上网是两条链路，维护功能不修改SIM路由或DNS。[原厂方案记录](docs/H53-STOCK-FIVEGHZ-20261208.md) · [App维护实现与限制](docs/H53-APP-STOCK-HOTSPOT-47.md)

取证组件默认总预算256MiB，硬上限3,000,000,000字节，缺省空闲保留512MiB；这不是对整个车机或其他应用日志占用的总限制。原有日志语义保留，不能把尚未取得的证据写成根因。[取证说明](docs/FORENSICS-45-20261205.md)

## 最近调整

| 日期 / 版本 | 调整 |
| --- | --- |
| 2026-12-01 · 44 | 持久首页恢复保存的自动连接和选机；实车有过自动连接并提交MAIN首帧的记录，整机冷启动另验。 |
| 2026-12-04～05 · 45取证 | 增加无人值守取证、统一空间预算、固定API18 helper、仅目标连接报头抓包及Windows可移植检查。 |
| 2026-12-07～08 · 最新UI | 集成批准的原生Apple风格首页/设置；修正材质生命周期、诊断面板与大字显示，加入默认石墨简洁模式和玻璃模式恢复。 |
| 2026-12-08 · 原厂5GHz | 已有原厂启动直接使用149/40MHz及用户音画触控正常的历史实车记录；不等于原偶发断联已修复。 |
| 2026-12-08 · 47～49 | 在最新UI接入永久热点维护；修复私有Dalvik缓存初始化及旧BusyBox/shell兼容，保留权限、锁、写前挂载核验与恢复边界。 |

## 测试包与验收状态

49 APK为6,616,668字节，SHA-256：

```text
4d2de0e4767bd21c40bcac43d71c9cea8dcefa516fec582749e83a3a44a47338
```

- 已完成：Windows构建；shared961/common448项零失败/错误（分别6/30项既有跳过）；WSL root事务17、状态流13、旧平台59项全通过；独立代码审查、同签名/DEX035验包、新增维护组件API18引用及78项旧保护资产核验。
- 已完成现场项：49同签覆盖并保留UID/数据目录，原生页面显示真实5GHz状态；本轮未改写系统热点文件、切频或重启。
- 未通过：49本轮CarPlay重连。47曾由用户确认音画触控正常，不能外推49通过；调试通道断开也不是已确定的CarPlay根因。
- 未测：App实际启用/恢复写入、重启与失败恢复、原生确认框取消/Back及长期稳定性。本轮用户选择仅测CarPlay。

## 安装与开发

仅对同包名、同签名设备覆盖安装，并保留已有认证与设置；不要为绕过签名或降级限制卸载应用。公开测试包不含独立认证资产、原厂固件或签名私钥。

构建49必须使用仓库内的固定版本脚本：

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script scripts/geely-stock-hotspot-49.init.gradle --console=plain
```

[详细构建与验包](docs/BUILD.md) · [安装与回退](docs/INSTALL.md) · [车测清单](docs/TESTING.md) · [文档导航](docs/README.md)

## 实机截图

计划于2026-12-09用户停车、车机上电且调试通道恢复后，补拍连接首页、显示/声音/HUD/诊断设置、热点状态，以及实际成功连接后的CarPlay主要界面，再提交到仓库。**本轮尚未发布这组截图**；不以原型或旧版本画面替代。页面来源版本、模式、采集日期及尚未通过项随图说明，未成功连接不展示为成功场景。

## 历史与来源

[43界面验收](docs/RELEASE-43-20261130.md) · [44自动连接](docs/AUTO-CONNECT-44-20261201.md) · [原生UI实现](docs/APPLE-NATIVE-UI-20261207.md) · [历史1.1](docs/RELEASE-1.1-20261118.md) · [历史1.0](docs/RELEASE-1.0-20261113.md) · [USB A基线](docs/USB-HOST-CDP-ACCEPTANCE-20261108.md)

历史候选、H52及上游资料保留各自日期和语境，不作为当前版本验收结论。问题反馈请附固件、APK身份、iPhone/iOS、连接方式及故障时间，见[本仓库Issues](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/issues)。

代码来源包括[shihabal3amri/DiPlay](https://github.com/shihabal3amri/DiPlay)与[xikai6282/DiPlay-Geely-Android43](https://github.com/xikai6282/DiPlay-Geely-Android43)，遵循[GPL-3.0](LICENSE)和[第三方许可](docs/THIRD_PARTY_NOTICES.md)。本项目不是Apple或吉利官方产品，未获得Apple CarPlay认证；认证与签名边界见[SECURITY.md](SECURITY.md)。
