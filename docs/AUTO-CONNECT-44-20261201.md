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
