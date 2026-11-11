# 吉利星越 2019 款 8600 开发与构建

本仓库独立维护星越 2019 款 8600 的 Android 4.3 / API18 CarPlay 适配。`mobile` 中的 `geelyUsb` 为车测变体，包名 `com.shihab.diplay.repair1.geely8600`；保留的 automotive、samples 及其他车型实现不构成本项目支持承诺。以下构建成功均不等同于实车验收。

## 8600 车测变体

2026-11-04：HUD 独占模式已按用户要求撤销，当前流畅度里程碑保留独占前的 HUD 行为、媒体23／导航11及既有 USB 修复；不再禁用或恢复原车应用，不要求重新安装高德。

当前源码在既有音频及 USB／媒体行为上收录 [USB 流畅度里程碑](USB-SMOOTHNESS-MILESTONE-20261104.md)的缓冲复用及帧时序诊断，实际安装身份见[当前状态](GEELY-8600-STATUS.md)。构建专用 B 变体需显式选择 B：

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B'
```

shared全量lint仍有既有问题，不能将构建成功表述为全量lint通过。HUD真实显示与异常恢复依赖独立实车验收。11月1日trial2的817项测试和默认关闭行为保留在[历史状态](GEELY-8600-STATUS.md)，不描述当前源码。

2026-11-08：`geelyUsb` 的 APP 运行时 USB 准备目标调整为 **Host（0）＋CDP**。
沿用初始有线发现入口和原厂命令桥，正常进入有线连接时按需准备。
开机启动仅负责打开 APP；自动进入有线连接还须启用原有自动连接并保存有线连接类型，未进入有线发现时不改端口。
不修改 `persist.sys.usb.config`、持久 ADB 端口或固件启动脚本，不新增开机服务或常驻轮询。
已有配置 6 的活动手机继续保护，原厂后续模式回切仍受现有有限重试约束，不循环锁定 CDP。
供电和故障状态正常且已是 Host/CDP 时，正常 APP 入口直接继续发现手机，不启动特权助手；空口等待不再触发自动断电重枚举。
普通构建及不匹配 API18/C3ALFUS/完整 H53 固件号的设备不启用此准备。
运行时切到 Host 会移除该 OTG 口的有线 ADB 功能；系统默认未改不等于所有运行态 ADB 均不受影响。
APP 正常入口、开机自动连接、网络 ADB、手机枚举及 CarPlay 稳定性均需在获授权的实车窗口验证。

使用仓库内 Gradle wrapper；以下命令在 Windows PowerShell 仓库根目录执行：

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:assembleGeelyUsb
```

普通构建未指定本地认证资产时，产物不具备独立连接手机所需的身份。需要车测时，先在本地将 `DIPLAY_AUTH_ASSETS_DIR` 指向已授权的认证资产目录，再构建；不得将认证文件提交到仓库。基础变体版本后缀为 `-H53-USB2`，可通过 `-PgeelyPerformanceStage=B` 选择 USB3-B 变体；A/B/C 是候选实现标识，不代表验收等级，未指定时为 `off`。

产物目录为 `mobile/build/outputs/apk/geelyUsb/`。交付前核对 APK 中的包名、版本、签名、API18/ARMv7 兼容与所选本地认证输入。覆盖安装要求包名和签名一致；发布包及校验值以[本仓库 Releases](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases)说明为准。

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
