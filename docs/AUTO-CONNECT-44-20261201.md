# 44 / 1.2.12-AUTO 启动自动连接候选

43的持久Host入口未读取既有auto_connect偏好，BootReceiver只打开无连接意图的首页，因此即使开启自动连接、已保存手机，也停在idle。旧设置页已有相应偏好，44将启动决策恢复到实际持久Host入口，不增加第二个连接所有者。

开启“打开DiPlay自动连接”时，新鲜启动使用已保存的USB/Wi-Fi方式；Wi-Fi仅使用与当前蓝牙后端匹配的已选iPhone。没有适用选机记录时留首页，不自动连接未知手机或弹选机。USB使用现有有线发现和配对链路，不要求蓝牙选机。关闭开机启动或自动连接时继续尊重原开关。

BootReceiver只传内部启动标记；Host也支持已有实例收到本次开机请求。明确连接或自动连接启动后消费本次自动请求，保存消费状态以跨配置重建；取消、断开、返回首页/设置、普通resume及重复启动标记不会重启被用户取消的连接。连接准备和等待始终更新现有右卡，真实MAIN首帧前不隐藏原车栏，保持43的左右卡片对齐。

用户同时要求桌面应用名称改为`diplay`。geelyUsb标签使用该名称；首页左上名称旁从实际安装包versionName读取基础版本（例如DiPlay 1.2.12），不再把版本拼进桌面名称，也不手动维护首页数字。

## 构建与验证

```powershell
.\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb '-PgeelyPerformanceStage=B' '-PgeelyWifiQuiet=false' --init-script scripts/geely-startup-44.init.gradle --console=plain
```

versionCode44、versionName1.2.12-AUTO，保留API18、原签名、单DEX035及helper、native16字节一致、LOG/无认证固件载荷门禁；不改变USB模式、NCM超时、音频与HUD。BootReceiver→真实Host的回归覆盖已保存Wi-Fi目标、USB、auto关、无手机/后端改变、已有窗口开机请求、用户取消/恢复/重复请求与重建。标题回归使用实际PackageManager版本信息。

离线回归只能证明连接请求和界面/生命周期边界；系统真正开机广播、原厂蓝牙/热点就绪、手机解锁/授权及最终CarPlay画面须实车核验。宿主安装后重新打开APP可以验证无手动Open的启动链路，不能替代实际整机冷启动；不自动重启车机。未安装或未取得实际画面前不宣称自动连接已实车验收。


## 2026-12-01 本轮交付结果

Windows shared878/common245零失败（shared3skip），Lint0错误6既有警告，同签名/API18/DEX035/helper/native16等严格门通过。业务源3d44ac25cad8c6f35f9bcf52bc68eb6d8c6e3bff，APK4,087,561字节，SHA-256 `767ba58951e4bba6e3b17a0a70875c04c61c1d55253f06c70390fffb44af60f3`；[已核验OSS包](https://meice-test.oss-cn-shanghai.aliyuncs.com/geely/apk/diplay-1.2.12-AUTO-44-20261201-767ba58951e4.apk)。上传及匿名完整下载均200并核SHA，车机从OSS下载后覆盖安装，实际/data/app安装包全SHA一致，UID10036/原有数据保留。

启动后没有由代理点击“打开连接”或重新选机，右卡自行发起保存的Wi-Fi连接；用户确认手机在旁边、蓝牙/Wi-Fi开启并允许提示。实际当前进程提交MAIN首帧、进入WirelessActive，真实CarPlay画面已检查；590→720变化走保留1920x720会话路径。首页截图显示DiPlay 1.2.12，桌面应用标签由实际已装相同SHA APK核为diplay。布局沿用已验收43。

用户明确“先不重启，保留新版，冷启动下次验证”，因此本轮只认定APP启动自动连接及本轮Wi-Fi画面通过，不将之描述为整机冷启动通过。未重启车机，不扩写USB重连/稳定性或长时间验证。车辆时钟约比电脑慢一小时，现场证据按当前boot/PID及截图哈希对应，不用主机墙钟时间误判日志陈旧。
