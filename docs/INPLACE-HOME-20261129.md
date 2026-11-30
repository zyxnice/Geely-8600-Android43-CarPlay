# 39 / 1.2.7-INPLACE 测试候选

本候选处理“点击打开连接只更新右卡”的体验。38 的两 Activity 连接等待方案未满足用户要求，本候选不沿用该 UI 验收结论。

从启动起由 `CarPlayHostActivity` 保留首页和真实投屏 Surface。USB/Wi-Fi 准备、解锁等待、失败、重试、取消、已配对手机选择在原右卡显示；顶部导航和左栏保持原位置。只有当前 MAIN 画面真实提交后，且前台、未手动留首页、未打开选机或设置时才揭示 CarPlay。普通断开等待旧控制器干净关闭后复用原首页；旧 owner 未释放时阻止重连和传输切换。

用户主动打开设置时保留成熟设置次页，连接标签或返回键恢复原 Host。设置关闭仅允许恢复原会话，期间替换会话则等待明确继续。系统权限和蓝牙配对属于用户触发的系统页面，不作为应用内连接等待页。

USB `runtime_no_verified_response` 已沿代码追至 helper 输出缺少可识别结果，新增错误/看门狗及空输出判别。保留现场没有 helper 原始输出和当时 logcat，不能确认实车根因，也不宣称 USB 故障已经修复。候选用于下一次停车取证；Host+SDP、charge guard、用户态 NCM、音频23/11及HUD保持既有实现。

## Windows 构建与验包

构建选择 stage B 与 LOG 诊断。候选输出身份由本次归档的 `geely-inplace-version.init.gradle` 覆盖为 versionCode 39、versionName `1.2.7-INPLACE`；应用标签为 `DiPlay 8600 1.2.7`。原有 Gradle 配置默认身份仍有历史用途，复现候选必须带版本 init 文件。

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script ../output/right-card-inplace-20261129/geely-inplace-version.init.gradle --console=plain
```

输出为 `mobile/build/outputs/apk/geelyUsb/mobile-geelyUsb.apk`。本次任务的 `apk-verification.json` 与 Windows 验证日志、提交回执、OSS 上传及完整下载回执一起归档。验包保留 API18、主/辅助 DEX035、同一 v1 证书、原16个 SO 逐字节一致、LOG标记、无认证或固件载荷，并核对持久 Host 的启动入口。

这是保留已有运行时认证数据的覆盖测试 APK。主机回归、编译和验包不代表 SDK18 物理原车栏、首帧、USB成功率或实车音频已验收。上车安装与取证需要重新确认车辆已停稳且测试方便；不自动连接、安装、重启或更改车机及中转隧道。
