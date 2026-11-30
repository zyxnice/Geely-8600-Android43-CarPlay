# DiPlay · 吉利星越 2019 款 8600 车机专用

> **当前已验收版本：43 / 1.2.11-INPLACE（2026-11-30）。** 持久首页中只更新右侧连接卡；左侧USB/Wi-Fi卡片等高排列，整体与右侧主卡片上下齐平。已从OSS覆盖安装到目标API18车机，保留数据；实装APK完整SHA-256为`9ecb73adc0e545e818aec725be4236fd56157b7e6da4da68bf9b6fc15bed3313`，用户确认本次界面验收通过。[安装包](https://meice-test.oss-cn-shanghai.aliyuncs.com/geely/apk/DiPlay-8600-INPLACE-1.2.11-43-20261130-9ecb73adc0e5.apk) · [版本与验收说明](docs/RELEASE-43-20261130.md) · [仓库内构建方法](docs/BUILD.md#43--1211-inplace-已验收界面版本)。本次界面验收不扩写USB首次成功率、冷启动或长期稳定性结论。下方较早版本的实装/候选状态为历史记录。


> **2026-11-29 最新离线候选39 / 1.2.7-INPLACE**：连接准备、失败、重试、取消及选机保留同一首页，只更新右卡；Windows编译、回归及严格验包已通过。实车尚未安装39，USB报错根因仍待停车取证。最近直接核实的实装为38/1.2.6-HOME，其两页UI已被用户否定；下方35/36为历史记录。[本候选行为、构建与验证边界](docs/INPLACE-HOME-20261129.md)。

> **1.2.4 测试候选已构建上传** · versionCode36，APK `f36073532aef`。修正本应用导航焦点引起的音乐压低，保留独立导航音量；正常有线准备改Host＋SDP，保护活动/未知枚举。869＋189相关测试零失败，Lint零错误。车机ADB离线，尚未安装，当前实车仍为下方1.2.3。[下载、机制与实车待验项](docs/NONDUCK-SDP-20261127.md)。

> **当前实车为 1.2.3＋原厂独立音频路由（2026-11-27 23:36）** · 原始1.2也再次出现导航过响，已按用户要求切回 `1.2.3 / versionCode 35`（APK `358377f01244`）。确认保存的自定义路由关闭了独立导航焦点；恢复原厂媒体23／导航11后，实际音轨和焦点通过，用户确认导航可单独调小、音乐正常。[本次排查与验证](docs/NAVIGATION-VOLUME-ROUTING-20261127.md) · [此前回退记录](docs/ROLLBACK-1.2-20261127.md)。USB更长时间、重连和冷启动仍待验证。

> **应用侧 USB 修复候选（2026-11-27）** · `1.2.3-USB-TEST` / versionCode `35`，应用名 `DiPlay 1.2 USB修复测试`。保留已枚举设备的 SDP 数据模式，使用独立只读 tmpfs 修正保护挂载在原厂进程中仍可写的问题。已从 OSS 下载装车，用户确认 CarPlay 画面、触摸和声音正常；本轮超过十分钟未复现掉线；退出重连、冷启动及更长时间仍待验证。需保留原安装的认证数据。[行为、证据及验证边界](docs/USB-APP-CHARGE-GUARD-20261126.md) · [构建说明](docs/BUILD.md)。

> **1.2 测试版（2026-11-21）** · `DiPlay1.2`，versionCode `32`，H53 CAP520 NOLOG。宽屏连接页左侧可切换 USB 与 Wi-Fi，并按连接状态提供重试或热点设置入口。CarPlay 画面可开启实时帧率显示，每 0.25 秒刷新一次。无线连接中断后，可在「设置 → 高级与诊断 → 保存诊断报告」导出最近 500 条中断记录。
>
> 已在 `C3ALFUS / 06.03.08600.H53.00060` 车机覆盖安装并启动该测试包（APK SHA-256 前 12 位为 `90e6d065abf4`）。此版本的 USB 与 Wi-Fi 长时间连接稳定性、无线音画同步效果仍待实车验证。[1.2 对应源码](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/tree/517f36b356b2426ef8a1b7eefb01d5081aff683c) · [1.2 构建说明](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/blob/release/h53-cap520-nolog/docs/BUILD.md)

> **GitHub 正式发布：1.1（2026-11-18）。** 在 1.0 基础上合入 H53 无线自动热点、原厂热点信息读取、默认无线自动连接、AAC 处理及播放时序诊断。APK 标识为 `1.1.0-H53-LOG` / versionCode 30。[1.1 下载](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v1.1.0) · [变更、安装与验证范围](docs/RELEASE-1.1-20261118.md)。无线视频声音落后约半秒的问题仍待实车排查，不能将本次发布视为音画同步已修复。

> **历史正式版：1.0（2026-11-13）。** 用户当时确认 USB 与 Wi-Fi 两种连接方式的问题均已解决。[1.0 回退包](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v1.0.0) · [当时的版本身份与验收记录](docs/RELEASE-1.0-20261113.md)。

> 1.0 沿用当前 APK 内容与签名，应用代码 `da26e77`、APK `fe2daa9ada75`。内部版本字段保留 `0.2.10-H53-USB3-B`；覆盖安装需保留认证数据，Wi-Fi 使用手动开启原车热点的现有流程。


本项目仅面向**吉利星越 2019 款、8600 版本原厂车机**，维护 Android 4.3 / API18 环境下的 CarPlay 适配，当前重点为 USB 连接、音视频播放、触控响应、连接恢复与 HUD 导航。

仓库已脱离原上游独立维护。博瑞 H52、其他吉利车型、其他年份或车机版本、BYD 及通用 Android 车机均不在本项目支持范围内。即使系统版本相同，也不能据此认定兼容。

## 适用范围

| 项目 | 当前范围 |
| --- | --- |
| 车型 | 吉利星越 2019 款 |
| 车机版本 | 8600 |
| 已记录硬件 | GEELY NL5QJ，BOARD=C3ALFUS |
| 已记录固件 | `06.03.08600.H53.00060` |
| 系统 | Android 4.3 / API18 |
| 当前适配重点 | USB CarPlay、音视频、触控、重连与 HUD 导航 |
| 车测应用包名 | `com.shihab.diplay.repair1.geely8600` |

上述硬件与固件来自已有现场记录，不代表所有标为 8600 的固件均已验证。请先核对车型、年份、车机和完整固件号。

## 历史 USB A 基线（2026-11-12）

以下保留当时的 USB 单模式验收与版本身份。当前发布与验证范围以顶部 1.1 记录为准。

用户确认：`milestone/usb-smooth-userspace-ncm-20261108` 所属的 USB 流畅版本作为当前 USB 连接方式的稳定基线；**CarPlay 通道打开及连接建立耗时过长，优化尚未完成；其他功能一切正常。** 本结论对应用户当前 USB 实车使用反馈。

| 项目 | 当前说明 |
| --- | --- |
| 版本称呼 | **A 版本：用户态 NCM＋Host/CDP 自动准备** |
| 基线分支 | [milestone/usb-smooth-userspace-ncm-20261108](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/tree/milestone/usb-smooth-userspace-ncm-20261108) |
| A 版本源码 | [3c6cc29](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/commit/3c6cc2930c686e820bf56de86fd9a1556862f7d6)，已收录于 main |
| A 版本安装包 | [c0628c96dede](https://meice-test.oss-cn-shanghai.aliyuncs.com/geely/apk/DiPlay-8600-smooth-host-cdp-3c6cc29-20261108-c0628c96dede.apk)；完整身份见[版本记录](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/blob/main/docs/USB-HOST-CDP-ACCEPTANCE-20261108.md) |
| 已知待优化 | CarPlay 通道打开、建立连接等待过长；不能表述为已解决或首次连接必成功 |
| 其他功能 | 用户确认正常 |

“稳定版本”是当前 USB 使用基线的定位，不将无线、其他车型、可选内核 NCM 或历史独立维护试验纳入此次确认。A 版本固定对应上述源码和 APK，不指 workspace52，也不沿用早期实验包的 A 编号。

### 分支与安装包身份

2026-11-12核对：GitHub里程碑分支的应用代码仍是原始 `c51d09c` 快照；A版本的Host/CDP自动准备整合提交为 `3c6cc29`，已在 `main` 中。本次只更新说明和状态，未把两份源码视作同一版本。需要构建与A包一致的应用代码时，以 `3c6cc29` 为准；原始 `4c21a50c057a` 包继续按历史记录保留。

## 历史状态（2026-11-04）

| 项目 | 最新结论 |
| --- | --- |
| 讯飞仅按键候选（11月4日） | 已定向安装并确认重启后加载，空闲录音停止、CPU采样约1%～2%；用户报告唤醒词仍有回复，与自动测试存在时间交叉，**仅按键验收尚未通过**。[状态、源码与恢复说明](docs/IFLYTEK-BUTTON-ONLY-20261104.md) |
| HUD 闪烁 | 行驶隔离确认原车高德的零值数据与 CarPlay 竞争覆盖；禁用后上下两处均不闪。用户随后自行卸载高德，反馈当前不再闪烁。 |
| 卸载原车高德后讯飞重试 | 讯飞约每 2 秒尝试绑定缺失的导航服务。已装独立兼容 APK，实车重启后讯飞自动绑定，连续 65 秒未再出现该重试。[解决方案与源码](docs/OEM-APP-REMOVAL.md#讯飞导航服务) · [下载独立桥接 APK](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/download/navigation-bridge-v1.0-20261103/Geely-NavigationBridge-1.0-20261103-66f37f2d008a.apk) |
| 卸载原车会员中心 | 在线移除后，系统仍反复尝试拉起原常驻服务，产生额外后台工作。实车重启后采样未再观察到会员中心启动，CPU 影响尚无同条件对照。[排查与处理记录](docs/OEM-APP-REMOVAL.md#会员中心) |
| 当前源码 | 收录 USB 流畅度里程碑：PCM、USB、TLS 缓冲复用及帧时序诊断；HUD 独占保持撤销。 |
| 最近核实的车上版本 | `tls-read-scratch`，SHA-256 前缀 `7ef58d64cb92`；用户认可大部分滑动明显改善，仍偶发长停顿。[里程碑与下载](docs/USB-SMOOTHNESS-MILESTONE-20261104.md) |
| 导航声音 | 保留原厂媒体23／导航11，用户已确认导航出声及方向盘调节声音；本次撤销未改音频逻辑。 |
| 已撤回候选 | 独占包 `44e915ea0b0c` 不再推荐安装；其测试与交付证据仅作历史记录。 |
| 尚待实车验证 | USB重复启动和长测、VPN重启授权问题仍保留。 |

此前 HUD 调整（2026-11-04）：用户卸载原车高德并反馈 HUD 不闪后，已撤销独占模式，恢复独占前的 HUD 行为，不再禁用或恢复原车应用。此次流畅度里程碑继续保留该行为、媒体23／导航11及既有 USB 修复。

[完整状态与历史记录](docs/GEELY-8600-STATUS.md) · [HUD 使用说明](docs/GEELY-8600-HUD.md)

11月1日至2日的 trial2、音频恢复和各轮排查记录保留在状态文档的历史部分，不代表已撤回独占包通过实车验收。无线连接及其他车型能力仍未验收。

## 后续重点：USB 与 Wi-Fi 流畅度

1.0 阶段用户确认 USB 与 Wi-Fi 连接问题均已解决；1.1 合入无线自动连接和音频诊断，后续继续排查无线音画不同步，并验证两种模式的画面连续性、滑动、触控与音乐功能，见 [1.1 发布说明](docs/RELEASE-1.1-20261118.md)。

1.0 作为后续优化与回退基线。历史 A 版和 Wi-Fi 试验记录保留，流畅度优化不以重新打开已确认解决的连接问题为默认前提。

[下载 1.0 正式版 APK](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/download/v1.0.0/DiPlay-8600-v1.0.0-20261113-fe2daa9ada75.apk)（源码 `da26e77`、SHA-256 `fe2daa9ada750f687c24894c1a323673ad0b375f6b692ecddee5772c41e06abb`）。需保留已有认证数据，手动开启原车热点并选择无线连接。

## 下载、安装与反馈

**[最新发布：1.1](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v1.1.0)**，支持 USB 与 Wi-Fi 两种模式，包含无线连接自动化和音频诊断。安装包与 SHA-256 校验文件见发布页；原始 1.0 和下方 A 版本入口保留作历史归档与回退。

**[GitHub Release：A版本 · 2026-11-12](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/tag/v2026.11.12-usb-stable-a)** · [下载A版本APK](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/download/v2026.11.12-usb-stable-a/DiPlay-8600-smooth-host-cdp-3c6cc29-20261108-c0628c96dede.apk)。标签：`v2026.11.12-usb-stable-a`；应用代码对应已验证的`3c6cc29`，标签另包含最新状态文档。

历史 USB A 版本使用 [A 版本 APK](https://meice-test.oss-cn-shanghai.aliyuncs.com/geely/apk/DiPlay-8600-smooth-host-cdp-3c6cc29-20261108-c0628c96dede.apk)，完整 SHA-256 与当时的验证范围见[版本记录](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/blob/main/docs/USB-HOST-CDP-ACCEPTANCE-20261108.md)。此前安装包和[11月4日记录](docs/USB-SMOOTHNESS-MILESTONE-20261104.md)仅用于历史追溯；[HUD独占包](docs/HUD-EXCLUSIVE-20261103.md)仍已撤回。

公开源码树已移除旧 H52/P21 安装包，保留其历史说明与源码快照供追溯；不改写 Git 历史。

安装与使用步骤见[星越 8600 安装说明](docs/INSTALL.md)。本项目仍在适配与排查中，安装前请阅读对应版本的限制和回退说明。

问题请提交至[本仓库 Issues](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/issues)，附上车型年份、完整固件号、APK 版本或文件名、iPhone/iOS 版本、连接方式和复现步骤。仅受理上述目标车型与车机范围的问题；诊断文件请先检查，勿公开凭据及配对记录。

Wi-Fi CarPlay 会话中断后，可以从 **设置 → 高级与诊断 → 保存诊断报告** 导出最近 500 条中断记录。记录区分控制连接、事件连接、视频流和 iAP2 通道，并附上会话持续时间及该次热点、网卡和内存快照。快照条目带采集延迟，EOF 等症状需要结合这些信息定位根因。CAP520 NOLOG 构建也会在本机保留这类事件。

## 开发与技术记录

- [文档导航：当前说明与历史记录](docs/README.md)：按用途区分现行入口、候选证据和历史计划。
- [当前版本与验证状态](docs/GEELY-8600-STATUS.md)：已装候选、功能提交、实车反馈与未完成事项。
- [HUD 接入与使用说明](docs/GEELY-8600-HUD.md)：默认开启、导航刷新与试验边界。
- [USB 问题与验收清单](docs/GEELY-8600-USB-ACCEPTANCE-CHECKLIST.md)：后续 USB 优化与验证的统一入口，包含待解决问题、暂定标准、验证顺序和结果表。
- [构建说明](docs/BUILD.md)：源码构建、8600 车测变体和打包边界。
- [8600 USB 排查总记录](docs/GEELY-8600-HANDOFF.md)：2026-10-27 的现场记录，按日期理解结论。
- [8600 USB2 历史适配记录](docs/GEELY-8600-USB2.md)：USB 自动准备过程与当时验证边界。
- [H52 历史版本记录](VERSION-HISTORY.md)、[API18 迁移审查](MIGRATION-REVIEW.md)、[上游变更记录](CHANGELOG.md)：用于追溯来源，不作为星越 8600 的功能或验收清单。

仓库保留的其他车型代码、上游文档和历史版本记录属于继承实现与技术资料，不构成继续支持这些车型的承诺。后续开发以星越 2019 款 8600 的实际需求与实车证据为准。

## 来源与许可

代码来源包括 [shihabal3amri/DiPlay](https://github.com/shihabal3amri/DiPlay) 与 [xikai6282/DiPlay-Geely-Android43](https://github.com/xikai6282/DiPlay-Geely-Android43) 的既有实现。独立维护不改变来源归属，继续遵循 [GPL-3.0](LICENSE) 与[第三方许可声明](docs/THIRD_PARTY_NOTICES.md)。

本项目不是 Apple 或吉利官方产品，未获得 Apple CarPlay 认证。认证资产及签名边界见 [SECURITY.md](SECURITY.md)；公开源码不包含独立认证或 Android 签名私钥。

