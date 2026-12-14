# 吉利星越 2019 款 8600 开发与构建

本仓库独立维护星越 2019 款 8600 的 Android 4.3 / API18 CarPlay 适配。车测变体是 `mobile` 模块里的 `geelyUsb`，包名 `com.shihab.diplay.repair1.geely8600`。仓库里保留的 automotive、samples 和其他车型实现，不代表本项目支持这些平台。下文所有“构建成功”都不等于实车验收通过。

对外分发前请按[发布流程](RELEASING.md)核对源码、签名、附件和预发布状态。用户下载入口见[下载页](DOWNLOADS.md)。

## 构建当前开发版

[mobile/geely-version.txt](../mobile/geely-version.txt) 是 `geelyUsb` 的版本来源。新包的 `versionName` 为完整四段数字，第四段自动写入 `versionCode`。在仓库根目录构建，勿传旧版本脚本。发包前按[版本规则](RELEASING.md)分配构建号。

~~~powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:assembleGeelyUsb :mobile:lintGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' '-Pkotlin.incremental=false' --console=plain
~~~

从 `mobile/build/outputs/apk/geelyUsb/output-metadata.json` 和 APK 的清单分别读回版本并与版本文件核对。开发版构建成功不改变 [GitHub 正式版](DOWNLOADS.md)。普通 `debug`、`release` 和独立导航兼容服务沿用各自的版本规则。

## 复现正式版 1.6.1.68

在独立目录检出标签 `v1.6.1.68`（`f2cff03`），确认版本文件为 `1.6.1.68`，使用上面的命令。构建环境为 JDK 25.0.3，采用 Stage B，保留诊断，构建进程不设置 `DIPLAY_AUTH_ASSETS_DIR`。另运行 `:mobile:assembleDebug` 验证通用变体。正式分发只使用已校验的 `geelyUsb` 产物，附件信息见[68 发布记录](RELEASE-68-20261214.md)。

本次直接使用实装的 68 版签名 APK。重新构建的文件不保证逐字节相同，若需分发不同文件，须按[发布流程](RELEASING.md)分配新构建号。

## 复现历史正式版 1.2.0.59

在独立工作目录检出原标签 `v1.2.0`（`a0827f6`）后再运行以下命令。该版发布于四段规则启用前，APK 内实际版本为 `1.2.26-AUDIO`、版本码 59。当前主分支拒绝旧版 `geely-*.init.gradle`，以免把不同代码标成历史包。

59 的[源码提交 `a0827f6`](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/commit/a0827f6348fdbe53f9c1eda4147edaad7e0fa74e) 以 58 为基础，使用 [59 版本脚本](../scripts/geely-audio-59.init.gradle)、Stage B 和原有签名，保留诊断。构建进程不设置 `DIPLAY_AUTH_ASSETS_DIR`，供已有认证的车机保留数据覆盖。Windows 复验时关闭 Kotlin 增量编译，避免旧缓存造成跨文件符号缺失。

~~~powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:assembleGeelyUsb :mobile:assembleDebug :mobile:lintGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' '-Pkotlin.incremental=false' --no-configuration-cache --init-script scripts/geely-audio-59.init.gradle --console=plain
~~~

产物为 `mobile/build/outputs/apk/geelyUsb/mobile-geelyUsb.apk`。核对版本、API 18、四个 DEX035、v1/v2 签名、玻璃资产及原生库。已分发的 [59 成品](RELEASE-59-20261212.md) 与 54、58 证书相同。其他环境重建的包需另行验签及计算哈希。声学效果和连接回归另见[测试清单](TESTING.md)。

> 复现 58 及更早版本时，先切到对应源码提交，再使用当时的构建参数和版本脚本。

## 58 / 1.2.25-GLASS

在 57 主线上构建，使用原签名和 Stage B、开启诊断。当前构建进程不设置 `DIPLAY_AUTH_ASSETS_DIR`。测试包供已配置认证的车机保留数据覆盖安装。

~~~powershell
.\gradlew.bat :mobile:assembleGeelyUsb :common:testDebugUnitTest :shared:testDebugUnitTest :mobile:lintGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script scripts/geely-glass-58.init.gradle --console=plain
~~~

标准窗口使用 `common/src/main/assets/diplay-glass` 里的 18 个 .dpg 文件。修改底图、几何或算法时，执行 `:common:testDebugUnitTest --tests '*DiPlayGlassAssetsTest.packagedPixelsEqualCurrentKit' --rerun`，测试先在 `common/build/outputs/glass/diplay-glass` 生成新文件，再与源目录逐像素核对。差异会使测试失败。检查当前清单、两种布局和差异后再更新源目录，重跑全量验证。不要把历史文件或测试截图一起打包。

验包时核对 APK 中 `assets/diplay-glass/` 下的路径和文件内容均与源目录相同。不要把后缀改成 .gz，Android 构建会展开该类文件。详见 [ADR-0021](adr/ADR-0021-precomputed-glass.md)。

## 57 / 1.2.24-WAKE

使用 [57 发布记录](RELEASE-57-20261212.md) 对应的源码和版本脚本。保留诊断，构建进程不设置 `DIPLAY_AUTH_ASSETS_DIR`。旧版本需切到相应源码后再构建，单换脚本只能改变版本标识。

~~~powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script scripts/geely-wake-57.init.gradle --console=plain
~~~

## 56 / 1.2.23-PARALLEL

使用源码提交 `eec0c7c` 和 `scripts/geely-parallel-56.init.gradle`。这个提交包含 55 的计时功能及 56 的修订。测试包开启诊断，构建进程不设置 `DIPLAY_AUTH_ASSETS_DIR`。已发布 APK 的校验值和测试结果见[56 发布记录](RELEASE-56-20261212.md)。

~~~powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script scripts/geely-parallel-56.init.gradle --console=plain
~~~

## 55 / 1.2.22-CONNECTTIME（已构建，未装车）

以下命令对应 [55 当时的构建快照](RELEASE-55-20261211.md)。55 没有单独的 Git 提交。在 56 的代码上切换版本脚本只会改变版本标识，无法还原 55 的行为。构建进程同样不设置 `DIPLAY_AUTH_ASSETS_DIR`。

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script scripts/geely-connecttime-55.init.gradle --console=plain
```

同包 ANW 对照文件 `anw-connect-poll-1s.enabled` 放在应用内部 files 或外部 Android/data/com.shihab.diplay.repair1.geely8600/files，下一次连接时生效，仅影响启用的厂商后端。默认策略与对照的真实收益须读 `CONNECTION_TIMING` 实车记录。

## 54 / 1.2.21-WIFISTART 测试包（12 月 11 日已装车，完整验收待测）

54 的版本身份由 `scripts/geely-wifistart-54.init.gradle` 固定：versionCode 54，versionName `1.2.21-WIFISTART`。它在53之上加快未遇到冲突、未恢复的新mDNS实例探测，改动和边界见 `vendor/jmdns/README.md`。M5完成代码、测试和本地提交，Windows完成全量测试、Lint、实际APK验包、独立审查和OSS分发；完整身份见[54发布记录](RELEASE-54-20261210.md)。主机上的服务发现提速不等于车上整次连接的收益，不含音画同步修复。52、53的recipe和已发布包保留。复现命令：

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script scripts/geely-wifistart-54.init.gradle --console=plain
```

54 没有新增开关。`shared` 的 mDNS 测试（`InterfaceMdns*`）会真的发出少量以测试名字注册的 mDNS 报文，运行约多 40 秒；在 Mac 上这些报文会到达构建机所在的局域网，Windows 构建机上是否外发没有核对过。

## 53 / 1.2.20-WIFILINK-AVDIAG 测试包（已构建，未装车）

53 的版本身份由 `scripts/geely-wifilink-avdiag-53.init.gradle` 固定：versionCode 53，versionName `1.2.20-WIFILINK-AVDIAG`。它在52之上减少无线拆除/重连中的多余线程等待，以及建链中的无用反向DNS查询（均在 `vendor/jmdns`，改动清单见该目录的README），并增加音频控制端口的读取和日志。不含音画同步修复；Wi-Fi 的改动只有主机测量，车上的连接时间没有测。内容和边界见[12 月 10 日变更记录](CHANGES-20261210.md)。52 的 recipe 和已发布的包不变。Windows已完成构建验包和OSS分发，身份与结果见[53发布记录](RELEASE-53-20261210.md)。复现命令与52相同，只换init脚本：

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script scripts/geely-wifilink-avdiag-53.init.gradle --console=plain
```

52 的两个对照开关在 53 里照旧有效。53 没有新增开关。

## 52 / 1.2.19-NATIVEFIX 测试包（已构建，12 月 10 日装车）

52 的版本身份由 `scripts/geely-nativefix-52.init.gradle` 固定：versionCode 52，versionName `1.2.19-NATIVEFIX`。源码在分支 `codex/native-repair-av-perf-20261209`，起点是 51 的 `43819d1`。Mac 上只做了实现和主机测试，没有产出 APK；Windows 已完成最终构建、验包、推送和 OSS 分发，实际包身份见[52 发布记录](RELEASE-52-20261209.md)。复现构建命令：

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script scripts/geely-nativefix-52.init.gradle --console=plain
```

构建前同样要让 `DIPLAY_AUTH_ASSETS_DIR` 保持未设置。验包沿用 51 的门禁：同包名、同 v1 签名、API18、单个 DEX035、三个 helper，以及 78 项受保护的 assets/native 不变。52 没有改本地库、JNI、5GHz 维护、USB 保护、HUD 和导航/媒体音量路由。用 51 的 recipe 或不带 recipe 构建出来的包不是 52，即使源码相同。

52 带两个只用于车上对照的开关。它们是普通的空文件，放在应用内部的 `files` 目录或外部的 `Android/data/com.shihab.diplay.repair1.geely8600/files` 目录下，下一次连接时生效，不会被应用删除，删掉文件后恢复默认：

- `audio-raw-head-feedback.enabled`：无线音乐的播放位置按 51 的方式回答（混音器取走的位置）。
- `video-newest-output-only.enabled`：主屏按 51 的方式只显示每轮最新的一张已解码画面。

装车后先读日志确认改动有没有起作用，再谈效果。音频看 `feedback_timing` 或 `track_plan` 行末尾的 `outputLatency=`：`platform:NNms` 表示采用了系统报告的 NN 毫秒，`none`、`unreported`、`implausible` 表示这台车上这项改动不起作用。视频看 `pipeline` 行末尾的 `pacePeriodUs=`（应接近 17,543）和 `paced=`（实际多交给显示的画面数，是否真的显示出来要拍屏确认），以及 `superseded=` 是否下降。这些都是软件计数，口型偏差和画面流畅度要用外部设备拍屏录音、在有和没有对照文件时各测几次。

主机测试的结果和没有覆盖的项目见[工作记录](aegis/work/2026-12-08-app-performance/20-checkpoint.md)。

## 51 / 1.2.18-PERF（2026-12-09 现场记录为车上版本）

版本recipe：`scripts/geely-perf-51.init.gradle`（构建前以文件实际身份为准）。Windows最终构建及验包仍使用原门禁，不在Mac产出分发包：

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script scripts/geely-perf-51.init.gradle --console=plain
```

构建前unset `DIPLAY_AUTH_ASSETS_DIR`，保留同包名/同签名/API18/单DEX035/三helper和既有native边界。除常规验包外核对六语言与fallback、Media3不可达入口裁剪、诊断预算异常路径、D1阻断/成功恢复。Mac主机测试不能替代H53音画、触控、USB长测或实际存储能力。最终APK大小、SHA和上传结果由Windows交付记录提供。

预算配置仍是`files/forensics/config.properties`（default256MiB，hard3,000,000,000B，free floor>=512MiB）。API18报告/audio新增长使用同一Store且不驱逐旧证据；旧超限/未知扫描如实拒绝，关闭不确认保留旧代。API29 MediaStore/SAF不在本次硬保证内，详见[ADR-0016](adr/ADR-0016-unattended-forensics.md)。

## 历史测试版 49 / 1.2.16-STOCK5G（2026-12-08）

49 的版本身份由 `scripts/geely-stock-hotspot-49.init.gradle` 固定。不带这个脚本的默认变体，或者用下文 43/45 的脚本，构建出来的都不是 49。在 Windows 仓库根目录执行：

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script scripts/geely-stock-hotspot-49.init.gradle --console=plain
```

产物是 `mobile/build/outputs/apk/geelyUsb/mobile-geelyUsb.apk`：包名 `com.shihab.diplay.repair1.geely8600`，versionCode 49，versionName 1.2.16-STOCK5G，minSdk 18。使用 Gradle wrapper 和已安装的 SDK，ANDROID_HOME/ANDROID_SDK_ROOT 指向 SDK。构建覆盖安装用的测试包时，`DIPLAY_AUTH_ASSETS_DIR` 必须**未设置**（设成空字符串不算未设置）。需要独立认证身份时，按下文已有的授权流程提供，认证文件不进 Git。

交付前要核对：同签名/v1，新增维护组件在 D8 之后的实际 API18 引用，应用和独立 helper 都是 DEX035，既有 assets/native 保护项不变，三份脚本的内嵌 SHA 一致。再运行 `python scripts/h53-stock-fiveghz/check_app_payload.py`。平台事务测试要在 Linux/WSL root 下执行，非 root 时会跳过，跳过不算通过：

```sh
python3 scripts/h53-stock-fiveghz/test_app_transaction.py -v
python3 scripts/h53-stock-fiveghz/test_app_state_flow.py -v
python3 scripts/h53-stock-fiveghz/test_app_legacy_platform.py -v
```

49 的 APK SHA-256 为 `4d2de0e4767bd21c40bcac43d71c9cea8dcefa516fec582749e83a3a44a47338`，6,616,668 字节。构建结果取决于机器、签名输入和工具链，不保证在任意环境下重建出相同的 SHA。49 已装车，原生页面读取 5GHz 状态正常，但 CarPlay 重连没有通过，见[完整版本记录](CHANGES-20261208.md)。

## 43 / 1.2.11-INPLACE 已验收界面版本

从仓库根目录运行以下命令。43的固定版本配置已纳入仓库，不再依赖仓库外的output目录；普通默认构建与旧quiet变体仍有各自历史身份，复现43必须带此init脚本。

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script scripts/geely-inplace-43.init.gradle --console=plain
```

输出`mobile/build/outputs/apk/geelyUsb/mobile-geelyUsb.apk`，包名`com.shihab.diplay.repair1.geely8600`，versionCode `43`，versionName `1.2.11-INPLACE`，应用标签`DiPlay 8600 1.2.11`，stage B、LOG。此包用于保留现有运行时认证数据的覆盖安装，不包含认证资产或固件。[版本与实车验收边界](RELEASE-43-20261130.md)。

以下39/35/36的构建与实装状态均为对应日期的历史记录。


2026-11-29 原位首页测试候选39使用 LOG、stage B及独立版本init；复现命令和实车待验边界见 [1.2.7-INPLACE](INPLACE-HOME-20261129.md)。下方35/36构建身份为历史记录，不用于生成39候选。

## 历史：36 / 1.2.4 车测变体（2026-11-27）

当时分支为 DiPlay 1.2.4 导航共存与SDP测试候选，沿用 H53 CAP520 NOLOG 变体。使用以下命令构建：

```powershell
.\gradlew.bat :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=true'
```

输出为 `mobile/build/outputs/apk/geelyUsb/mobile-geelyUsb.apk`，车机应用名为 `DiPlay 1.2 USB修复测试`，versionName 为 `1.2.4-USB-TEST`，versionCode 为 `36`，可覆盖同签名的32～35。此包不含认证资产，需覆盖安装并保留已有认证数据。该变体裁剪常规日志和三个未使用的 Bouncy Castle Picnic 数据文件，保留最近 500 条 Wi-Fi 断连记录。

36 的行为与装车记录见[导航共存与 SDP 候选](NONDUCK-SDP-20261127.md)。当时已构建并上传 36，因 ADB 离线未安装，车上仍为 35。

应用侧 USB 候选的行为与实车限制见 [USB 修复说明](USB-APP-CHARGE-GUARD-20261126.md)。使用 `scripts/verify-geely-usb-charge-apk.py APK --baseline 已安装1.2.apk --report 校验结果.json` 检查版本、同签名升级、API18、独立 helper DEX035、用户态 NCM、原生媒体库一致、无认证/固件载荷及主 APK 日志裁剪。此前的 1.2 / 32 和 `verify-geely-usb-apk.ps1` 中旧 USB1/USB3 命名规则均按历史产物保留。

当时省略 `-PgeelyWifiQuiet=true` 时，分支默认构建 CAP520 LOG 对照包。要复现 [1.1 正式版](RELEASE-1.1-20261118.md)，请检出 `v1.1.0` 并按该标签的构建说明操作。

以下 2026-11-13 的开关撤回描述属于原始 1.0 发布记录。

2026-11-13 后续确认：当前 APK 已按用户验收定为 [1.0 正式版](RELEASE-1.0-20261113.md)，
USB/Wi-Fi 连接问题均已解决，后续重点是两种模式的流畅度。1.0 沿用下面精简源码与构建产物，
仅晋级正式发布名称；APK 内部版本字段未改为 1.0，后文试验发布描述按历史阶段理解。

2026-11-13：[Wi-Fi 蓝牙隔离精简测试版](WIFI-CONNECTION-STATUS.md)源码为 `da26e77`，
使用下述原有 B 变体构建，不再提供 `geelyWifiTrial`、`geelyWifiQuiet` 或日志对照构建开关。
本次 Release 是不含认证资产的覆盖测试包，构建时不设置 `DIPLAY_AUTH_ASSETS_DIR`，
仅适用于已保留运行时认证身份的设备；不能把它当作后文所述独立安装包。
版本字段沿用 `0.2.10-H53-USB3-B`，请用文件名和 SHA-256 区分产物。

2026-11-04：HUD 独占模式已按用户要求撤销，当前流畅度里程碑保留独占前的 HUD 行为、媒体23／导航11及既有 USB 修复；不再禁用或恢复原车应用，不要求重新安装高德。

当前源码在既有音频及 USB／媒体行为上收录 [USB 流畅度里程碑](USB-SMOOTHNESS-MILESTONE-20261104.md)的缓冲复用及帧时序诊断，实际安装身份见[当前状态](GEELY-8600-STATUS.md)。构建专用 B 变体需显式选择 B：

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B'
```

shared全量lint仍有既有问题，不能将构建成功表述为全量lint通过。HUD真实显示与异常恢复依赖独立实车验收。11月1日trial2的817项测试和默认关闭行为保留在[历史状态](GEELY-8600-STATUS.md)，不描述当前源码。

### 2026-11-08 main 收录的画面流畅版本与 USB 准备

main 合入 `milestone/usb-smooth-userspace-ncm-20261108`，保留已归档的用户态 NCM 传输、音视频及触控实现，
合入 APP 运行时 Host（0）＋CDP 准备和受限内核网卡 UP 代码。
`GEELY_USB_RUNTIME_RECOVERY=true`，`GEELY_KERNEL_NCM=false`；后者继续选择用户态 NCM/VPN，
因此新增内核网卡 UP 功能在本分支默认路径不执行，不会扫描并启用其他网卡。
将来显式启用内核分支时，它才对当前绑定的 iPhone cdc_ncm 网卡按需 UP；该开关不是用户态连接的前置条件。

正常有线初始发现按需准备 Host＋CDP；已满足状态就继续发现，不调用角色准备 helper。
开机启动仅打开APP，自动进入有线准备还取决于既有自动连接和保存的有线连接类型；未进入该流程时不操作端口。
活动配置6手机保持原链路，允许其原有SDP/CDP，不为改变充电模式重枚举。移除旧的空发现定时断电路径；
保留原有精确开机role=-1故障恢复和有限重试约束。普通构建和不匹配API18/C3ALFUS/完整H53的设备不启用准备。
不改系统默认、persist或固件启动文件；运行时切Host仍会移除该OTG口的USB ADB function，不能把默认未改等同于有线ADB不中断。

内核备用路径不写死 `usb1`，在启用前后匹配USB枚举全身份、配置6、固定控制器、cdc_ncm、ifindex、MAC和接口alternate。
已UP跳过，DOWN每绑定最多尝试一次固定 `busybox ifconfig <当前网卡> up`，回读后等待本接口可用link-local IPv6。
失败/取消/关闭不DOWN，不设置IP、路由、DNS或IPv6开关。6秒租约、调用端最多等待7秒、helper看门狗8秒，
挂起Binder保持单飞；取消无法撤销已发出的ioctl，最终校验到按名称操作仍有有限竞态。

源码 `3c6cc29` 已构建为独立认证包 `c0628c96dede` 并实车覆盖安装，用户随后确认验证后无明显大问题；
当时的安装身份与验收范围见 [USB A 基线记录](USB-HOST-CDP-ACCEPTANCE-20261108.md)。该次实测后仅补充了说明文档。
这不改变历史实车包 `4c21a50c057a` 的身份和验证范围。
原安装包记录及下载保持在[11月8日里程碑](USB-SMOOTHNESS-MILESTONE-20261108.md)，
新代码的本地证据和未覆盖项见[整合记录](aegis/work/2026-11-08-smooth-usb-integration/20-checkpoint.md)，
内核UP边界见 [ADR-0012](adr/ADR-0012-kernel-ncm-interface-preparation.md)。首次连接成功率、冷启动及长期稳定性仍需独立验收。

## 普通构建、认证资产与交付核对

下列命令用于普通本地构建，版本来自 [mobile/geely-version.txt](../mobile/geely-version.txt)。在 Windows PowerShell 中进入仓库根目录后执行。

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:assembleGeelyUsb
```

普通构建未指定本地认证资产时，产物不具备独立连接手机所需的身份。已有设备覆盖包保留运行时认证身份；独立认证车测才在本地将 `DIPLAY_AUTH_ASSETS_DIR` 指向已授权的认证资产目录，再构建，不得将认证文件提交到仓库。性能阶段及无线诊断开关不再改写版本号。A/B/C 是候选实现标识，不代表验收等级，未指定时为 `off`。

产物目录为 `mobile/build/outputs/apk/geelyUsb/`。交付前核对 APK 中的包名、版本、签名、API18/ARMv7 兼容与所选本地认证输入。覆盖安装要求包名和签名一致；发布包及校验值以[本仓库 Releases](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases)说明为准。

## 无人值守取证组件（ADR-0016，分支 feat/unattended-forensics-20261204）

不改变既有构建参数：仍使用 `-PgeelyPerformanceStage=B` 与 geelyUsb 变体。新增内容均为独立产物：

- `libdiplay_forensics.so`（App 进程 TCP_INFO）与 `libdiplay_capture.so`（仅 root helper 加载的抓包），各 4 ABI，
  `shared/src/main/jni/Android.mk` 末尾两个独立模块，`-fvisibility=hidden`；
- `assets/geely-forensics/helper.dex`（任务 `:shared:packageGeelyForensicsHelper`，仅 `GeelyForensics{Helper,Capture,Policy,Snapshot}`，
  android-18 bootclasspath、min-api 18、DEX035）；既有 `assets/geely-usb/helper.dex` 的源码清单与任务未改。

宿主验证（不需要车机）：

```
./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest -PgeelyPerformanceStage=B
cc -std=c99 -Wall -Wextra -Werror -I shared/src/main/jni shared/src/main/jni/forensics_socket.c \
   shared/src/test/native/forensics_socket_test.c -o /tmp/fx_socket && /tmp/fx_socket
cc -std=c99 -Wall -Wextra -Werror -fsanitize=address,undefined -I shared/src/main/jni shared/src/main/jni/forensics_capture.c \
   shared/src/test/native/forensics_capture_test.c -o /tmp/fx_capture && /tmp/fx_capture /tmp/fx-capture-test
# Linux root 才运行（真实 AF_PACKET 于 lo）：shared/src/test/native/forensics_capture_linux_test.c、scripts/linux-packet-length-probe.py
python3 -m unittest scripts/test_verify_geely_forensics_apk.py
```

发版门禁（在既有 `verify-geely-usb-apk.ps1` 等之外追加，不替代、不放宽）：

```
python3 scripts/verify-geely-forensics-apk.py --apk <候选.apk> --baseline-apk <基线.apk> --expect-protected 17 --report gate.json
```

基线须为同一台机器、同一检出路径构建的不含本组件版本（原生库嵌入构建路径与 build-id，跨机器/跨路径不可逐字节比较）。
门禁要求：基线全部 `.so` 与全部 assets（含 `geely-usb/helper.dex`）逐字节一致；新增仅 4×`libdiplay_forensics.so` +
4×`libdiplay_capture.so` + `geely-forensics/helper.dex`；两库各自只导出一个 JNI 入口、导入在各自允许表内；helper dex 只含 forensics 四类。
45 候选的精确 Windows 构建/门禁命令见 `docs/FORENSICS-45-20261205.md`。

运行时：仅 `RuntimeDiagnostics.enabled()` 且完整 H53 构建时由 Host 启动；配置文件 `files/forensics/config.properties`
（`limitBytes`、`freeReserveBytes`，缺省 256 MiB / 512 MiB，硬上限 3,000,000,000 字节）。未在车机执行：Dalvik/app_process、
OEM 桥、AF_PACKET/BPF、降权、API18 dlopen、性能与业务验收；首装后以能力表（每个故障包 `*/capabilities.json`）确认各层状态。

## 继承的通用构建与打包说明

以下保留源码构建、认证资产与签名边界；通用 debug/release 不替代上面的 8600 车测变体。

Requirements: JDK 25, Android SDK 37, NDK 28.2.13676358 and the included Gradle wrapper.

## Source and CI builds

```sh
./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintDebug :mobile:assembleDebug
```

The resulting source-only APK contains no accessory identity. Standalone CarPlay requires runtime authentication provisioning. Tests generate synthetic identities at runtime; no test private-key files are tracked.

## Local release packaging

Provide an external asset directory using `DIPLAY_AUTH_ASSETS_DIR`. The directory must contain exactly the intended runtime files under `offline-mfi/identity.pk8` and `offline-mfi/certificate.p7b`. Neither file belongs in Git. The build permits those two files only when this explicit input is set and rejects unexpected credential containers elsewhere in APK assets.

Set `ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD` locally for your Android signing key. Never commit these values or the keystore. Different signing keys cannot update an existing project-signed installation.

```sh
./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintRelease :mobile:assembleRelease
```

Output: `mobile/build/outputs/apk/release/mobile-release.apk`. The release APK deliberately contains the experimental identity described in the notices; it is extractable by recipients. The separate Android signing key is not included. The retired build-beta.py helper is not used; this Gradle workflow uses explicit environment inputs.

The public release source archive corresponds to the tagged source and excludes runtime identities, signing keys, local configuration and build output.

## Standalone car-test APK

Use `:mobile:assembleStandaloneDebug` for a test APK that must connect to an iPhone:

```sh
DIPLAY_AUTH_ASSETS_DIR=/absolute/path/to/runtime-assets ./gradlew :mobile:assembleStandaloneDebug
```

This task refuses missing or empty runtime inputs. `assembleDebug` remains an identity-free
source/CI build when the explicit asset input is absent; do not install that output as a
standalone car-test package. Before delivery, verify both `assets/offline-mfi/identity.pk8`
and `assets/offline-mfi/certificate.p7b` in the APK against the selected local inputs.
Update the existing test app without uninstalling it to preserve its settings.
