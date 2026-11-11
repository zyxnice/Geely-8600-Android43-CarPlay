# 吉利 8600 维护仓库

- 本 checkout 的构建、安装说明见 README.md、docs/BUILD.md、docs/INSTALL.md；工作区授权与 OSS 分发规则见 D:/geely/AGENTS.md。
- 专用包 com.shihab.diplay.repair1.geely8600，API18/C3ALFUS/06.03.08600.H53.00060；构建使用 Gradle wrapper 和 -PgeelyPerformanceStage=B，认证资产必须显式输入。
- HUD 生命周期参照 shared/src/main/java/com/shilapi/xcertplay/hud/GeelyHudTrialPolicy.kt 与 GeelyHudTrialOutput.kt；保持同一 owner、代次失效及清屏顺序。
- 固定特权桥参照 compat/GeelyUsbOemBridge.java、GeelyVpnConsentHelper.java；HUD独占控制已于2026-11-04撤销，不新增原车应用启用状态操作。
- 已授权的8600 root排障使用原厂 `usbprotect` transaction22及 `scripts/invoke-geely-oem-command.ps1`；先实际执行id核验，方法、长日志导出与能力边界见 `docs/GEELY-8600-ROOT-DIAGNOSTICS.md`。普通shell不是root、没有su不代表此原厂入口不可用。
- iPhone USB 等待/无法识别的 2026-11-08 排查见 `docs/IPHONE-USB-DISCOVERY-INCIDENT-20261108.md`：区分未枚举与配置2/USBMUX失败；407ed测试候选关闭自动准备，开机role1下不会自行恢复HOST。HOST/SDP加数据支路重插后曾恢复识别，但完整连接未恢复、回退角色-1未验证成功；该记录不授权重跑系统试验。
- 设置 UI 参照 common/src/main/java/com/shilapi/xcertplay/DiPlayActivity.kt；启动参照 BootReceiver.kt。
- HUD现行行为见 docs/GEELY-8600-HUD.md；ADR-0010已撤销，仅保留历史。
- 讯飞仅按键维护候选参照 scripts/iflytek-button-only/README.md、docs/IFLYTEK-BUTTON-ONLY-20261104.md 与 ADR-0011；不参与DiPlay构建。原厂APK/ODEX、反编译树、生成产物和现场日志不入库；当前仅按键验收未通过。源码归档或推送不授权再次操作车机，测试用户唤醒词时禁止同时自动触发语音入口。
- 验证：:shared:testDebugUnitTest :common:testDebugUnitTest :mobile:assembleGeelyUsb :mobile:assembleDebug；脚本 scripts/verify-geely-usb-apk.ps1 与 verify-geely-navigation-apk.ps1。HUD 显示与 USB 稳定性需实车单独验收。
- 2026-11-03 HUD 独占测试包已生成／分发，用户随后授权提交、推送并更新 GitHub 说明；不连接或安装到车机。沿用 audio-mix-rollback 9d2283914adc 的音频配置。

- 2026-11-04 用户要求撤销HUD独占模式，恢复5833883应用逻辑，保留HUD、音频、USB修复；同步提交推送说明，不连接或安装到车机。
