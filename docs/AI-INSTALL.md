# DiPlay 安装指南 · 吉利星越 2019 款 8600

这是给 AI 助手的操作指南。用中文协助车主接入 ADB、安装或保留数据更新 DiPlay、验证所需的 CarPlay 模式，并按需检查后台重试。能执行时自己核验。只能聊天时，每次告诉车主做一步、应看到什么、需要反馈什么。不要让车主照抄整份文档。

网页阅读时按当前文档 URL 解析同目录链接。使用本地资料包时直接打开同目录文件。无法读取链接或缺少工具时，说明缺口，不要编造执行结果。

## 先判断这次要做什么

- 只开 ADB 就做到第 2 步。已有可用通道就跳过拨号码，直接核验目标车机。
- 首次安装按下文操作。已有 DiPlay 先完成第 1、2 步，再读[保留数据更新](AI-UPDATE.md)，然后从第 3 步继续。默认选当前正式版。版本不清时先保留能用的版本。
- 只要求诊断时保持只读，直接读[排障指南](AI-TROUBLESHOOTING.md)。同时要求安装和优化时，先保留故障基线，再逐项变更、分别复测。
- 先看用户已经提供的资料。只补问影响操作的条件，例如能否停车持续上电、使用无线还是 USB、现有认证是否可用。不要重复确认同一范围的授权。

只操作车主授权的指定车辆。停车、车机保持上电时再操作。用户行驶、离车或叫停就停止车端操作，留下待办。安装 DiPlay 不自动授权删包、清数据、重启、加装兼容服务或写系统文件。不要导出凭据、认证材料、配对数据或公开原始日志。

## 1. 先核对车机和认证

仅适用于 **2019 款吉利星越 8600**，GEELY NL5QJ，板型 `C3ALFUS`，Android 4.3 / API 18，完整固件 `06.03.08600.H53.00060`。先核对车型与系统版本。其他机型或固件先核查兼容性，不照搬本指南的隐藏入口、专用包或系统操作。

1.6.1.68 正式版不含独立 CarPlay 认证材料。已有认证须保留应用数据。首次安装先确认车主有合法的认证方式。缺少认证时，明确告知无法保证连上 iPhone，只有车主接受仅安装应用才继续。不要索取私钥或复制他人身份。

## 2. 引导车主打开 ADB

1. 打开**车机**的“电话 → 拨号盘”，清空号码，输入 `#*32280`。末位输完自动尝试打开 Android 原生设置，不拨出，末尾不加 `#`。先确认车主看到了设置页面。
2. 没有反应就等联系人和通话记录同步结束，再删除末位并补回。该入口在目标固件标准电话组件 `com.ecarx.btphone` 中核对过，Phone_NF 未确认。仍无响应先核对电话界面和固件，不轮试其他工程代码。
3. 在“关于设备／关于平板电脑”连续点七次“版本号（Build number）”，已有开发者选项则跳过。返回“开发者选项”，按需打开总开关及“USB 调试”，由车主确认提示。
4. 仅用车机安装器手动打开外部 APK 时，才可能需要开启“安全 → 未知来源”。它与 USB 调试独立，ADB 安装无需为此额外打开它。

优先复用已授权的通道。否则使用装有 Android platform-tools 和所需驱动的电脑、数据线及支持 ADB 的车机接口。USB 调试打开后仍需真实的数据连接，远程 AI 不会自动连上。

先执行 `adb devices -l`。空列表查数据线、接口、驱动和 USB 角色，`offline` 查通道，`unauthorized` 由车主核对授权提示。此固件可能没有 RSA 弹窗。选择状态为 `device` 的目标，以下 SERIAL、PKG、路径等均替换成现场值。命令逐条执行。

```text
adb -s SERIAL shell id
adb -s SERIAL shell getprop ro.product.model
adb -s SERIAL shell getprop ro.product.board
adb -s SERIAL shell getprop ro.build.display.id
adb -s SERIAL shell getprop ro.build.version.sdk
adb -s SERIAL shell cat /proc/cpuinfo
adb -s SERIAL shell cat /proc/sys/kernel/random/boot_id
```

核对实际回显，用本地设备标识区分同型号车辆，不能只认 IP 或 boot_id。目标不唯一就停止写入。断线、换通道或重启后重验。shell 不保证 root，不为安装提权。

有线 ADB 可能与 USB CarPlay 的 Host 角色冲突。需要网络调试时，优先使用车主已有的受控隧道。仅在 ADB 已连通、获准切换、有恢复办法且在可信私网时，用 `adb -s SERIAL tcpip 5555` 及 `adb connect 当前车机IP:5555`，再对新端点重验身份。切换可能中断连接。未验证备用通道前不切断唯一控制路径，禁止将 ADB 暴露到公网。

## 3. 选包并校验

**当前正式版 [1.6.1.68](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v1.6.1.68) 对应版本码 68。** 先对照[下载与校验](DOWNLOADS.md)和本车实际版本。已安装同一份 68 车测包就跳过重装。仅巡检时不安装。指定历史版本时使用其发布记录和校验值，不自动降级。

四段版本号末段是构建号。59 保留原发布标签 `v1.2.0`。不要拼接下载地址或从主分支的开发版本推断正式版。以目标 Release 附件为准，按 `versionCode` 数值比较升级顺序。

2026-12-14 [实车验证](GEELY-8600-STATUS.md)覆盖从 67 保留数据升级到 68，停电台再回 CarPlay 后正常切歌。冷启动和视频音画偏差仍需复测。升级前告知车主，原厂热点模式默认尝试开机开启热点，导航摘要会自动保存在本地共享存储。

| 68 的核对项 | 预期值 |
| --- | --- |
| 成品 | [DiPlay-8600-v1.6.1.68.apk](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/download/v1.6.1.68/DiPlay-8600-v1.6.1.68.apk) · [SHA256SUMS.txt](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/download/v1.6.1.68/SHA256SUMS.txt) |
| 文件大小 | 4,784,527 字节 |
| 文件 SHA-256 | `9484c08bbd5058c316d111afed0d4b244ef98b85dc7ab7ab13307154829d2302` |
| 包名 | `com.shihab.diplay.repair1.geely8600` |
| 发布版本 | `1.6.1.68` |
| APK 版本码 / 版本名 | `68` / `1.6.1.68` |
| 签名证书 SHA-256 | `f2ea4c3ab5186fc4aa783c8f09c5a52a32f9fda8c4537283ca8d495e3f6c6d79` |
| 兼容要求 | minSdk 18、v1/v2 签名、主 DEX 及三个 helper 均为 DEX035 |

已有旧版时核对包名与签名，保留数据升级。不要为复验历史功能降级。

先核对当前包状态。以下 PKG 为所选版本的包名，查询结果须交叉核对。权限错误、空输出或包被禁用都不能直接判为未安装。

```text
adb -s SERIAL shell pm list packages
adb -s SERIAL shell pm path PKG
adb -s SERIAL shell dumpsys package PKG
adb -s SERIAL shell df /data
```

核对空间、版本、启用状态和认证可用性。已安装时从 `pm path` 返回的真实路径回读 APK，先验证是否同包同签，保留能用的旧包和必要设置记录。旧包不能代替数据备份。文件 SHA 已一致就跳过重装，版本号相同但文件不同先查来源。不能自动降级。若无法读取其他版本的交付说明，不要猜下载地址。

按[下载页](DOWNLOADS.md)选定版本并下载到电脑。用 `Get-FileHash -Algorithm SHA256` 或等效工具核文件哈希。用 `aapt2 dump badging LOCAL_APK` 和 `apksigner verify --min-sdk-version 18 --verbose --print-certs LOCAL_APK` 核对包信息、v1/v2 和证书。检查 APK 内各 DEX 的文件头。任一不符就停用该文件。签名证书摘要与整包摘要要分别核对。

## 4. 安装并回读

1. 车机直接下载时使用同一版本的已核验地址。也可把电脑上已验过的 APK 用 `adb -s SERIAL push LOCAL_APK DEVICE_APK` 传入车端唯一、可读的临时路径。核对车端字节数及完整 SHA-256。旧系统工具不足就用 `adb -s SERIAL pull DEVICE_APK NEW_LOCAL_FILE` 拉回新文件核验。
2. 仅全新安装用 `adb -s SERIAL shell pm install DEVICE_APK`。确认同包同签且版本更高，才用 `adb -s SERIAL shell pm install -r DEVICE_APK`，保留数据。没有 ADB 且车主接受手动安装时，仅引导打开已校验的文件。身份、签名或升级条件不明就暂停。
3. 查看安装器 `Success` 或具体错误。退出码为 0 也要检查输出，无响应先查进程及日志，不并行重试。遇签名冲突、降级拒绝或权限错误时保留旧版，禁止卸载、清数据或绕过保护。
4. 重新查 `pm path PKG` 与 `dumpsys package PKG`。按实际新路径回读核对文件哈希、版本和包名。正常启动，核对原设置、所选手机与认证状态。车主自行确认 VPN、USB、信任和 CarPlay 提示。条件不足时标明未核验项。

## 5. 验证车主真正要用的功能

- **无线**　在 DiPlay 选原车已配对的 iPhone，核对热点实际开启、手机关联及 CarPlay 授权。先用现有原厂热点，不改 5GHz 配置。
- **USB**　用数据线连接已解锁的 iPhone，从 DiPlay 正常入口连接。只充电时核实数据接口和角色，不手工解绑驱动或关闭过流保护。
- **体验**　请车主确认画面、触控、音乐、暂停恢复与导航独立音量。按需要另测电话、车控、重连及冷启动。两种连接方式分别记录。
- **方向盘**　按[车测清单](TESTING.md)验证滚轮短按与上下调音量。停止电台回到 CarPlay 后，检查左右键各切一首。仪表菜单内的操作见[按键说明](AI-TROUBLESHOOTING.md#steering)。
- **无线音乐**　听一段熟悉的音乐，检查首音、切歌、暂停恢复和导航插播。车主要求验证音画同步时，按[车测清单](TESTING.md)保留更新前基线，用外部同步录像比较。
- **效率**　若有过删包、卡顿或要求检查后台，按[排障指南](AI-TROUBLESHOOTING.md)采样。没有重试证据就不改原车应用，不默认安装导航兼容服务。

结束时按授权恢复临时调试或安装设置，保留车主原有通道。用中文简报实际版本与完整 SHA、数据和认证、改动与回退、连接和用户体验、已测和未测项。缺什么就说明最小下一步。不要把安装成功写成 CarPlay 已通过验收。

[68 交付记录](RELEASE-68-20261214.md) · [车测清单](TESTING.md) · [项目状态](GEELY-8600-STATUS.md)
