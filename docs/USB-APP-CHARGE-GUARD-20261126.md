# DiPlay 应用侧 USB 连接修复候选

当前候选是 `1.2.1-USB-TEST` / versionCode `33`，包名沿用 `com.shihab.diplay.repair1.geely8600`。用户授权将修复放在 DiPlay 内，并允许修改原厂运行配置。此候选不包含原厂 APK/ODEX 补丁。公开分发包不含认证资产，必须覆盖安装、保留已有数据；不要卸载或清数据后安装。

[下载测试APK](https://meice-test.oss-cn-shanghai.aliyuncs.com/geely/apk/DiPlay-8600-USB-app-fix-1.2.1-20261126-807087316042.apk)，大小2,808,353字节，SHA-256为`807087316042f46432e98fdc878d8ff31c131ad9be9b5524757df17cd52d82b9`。OSS上传与匿名完整下载均返回200，下载hash与本地相同；核验收据在`D:/geely/output/app-usb-charge-20261126/oss-upload-receipt.json`。未安装到车机。

## 现场原因

2026-11-26 两次成功建立 CarPlay 后约300秒发生断线。第二次记录显示：`UsbProtectProvider status=charging` → 原厂 KC2 observer 9 → `setOTGDCP` → USB 移除；Host角色与供电配置本身正常。随后原厂八秒定时器改回CDP仍未恢复枚举。普通充电通知触发的DCP切换与真正的过流保护应区分。

同日07:59:47的软件对照中，临时SDP并短暂重接供电后，07:59:50出现配置2、07:59:56进入配置6，证明该现场至少有一次无需拔插的软件恢复。证据在工作区外 `D:/geely/output/usb-recovery-20261126/`，不提交原厂产物和现场日志。

## 应用行为

连接前仍由既有准备逻辑先切Host、再设置CDP。实际空发现持续两秒后，仅在目标总线无任何下游设备、健康供电且配置明确时，允许每个恢复实例一次SDP与500ms供电重接。预算在启动前消耗，失败不循环断电；状态变化停止处理，恢复只操作本次拥有的改动。新进入配置6的数据会话保留当前SDP/CDP。

USBMUX选定配置6后、NCM打开前，DiPlay为这一枚举身份获取充电模式保护。独立root helper在覆盖前打开真实sysfs FD；以seek0重新读取驱动状态，并核验Host、供电、故障、总线号/设备号/VID/PID/完整描述符hash。使用只读bind覆盖固定的`charging_mode`写入口，拦住原厂通过该路径切DCP。父挂载必须保持可写，App、helper和system_server须看到同一只读覆盖。绝不把覆盖文件的内容当作真实硬件读回。

启动具有八秒绝对期限、私有可撤销lease和已accept socket取消；原厂Binder只负责短启动，全部标准FD脱离后后台helper通过鉴权socket保持生命周期。每秒心跳，五秒超时；会话退出、手机变化或状态异常即卸载。STOPPED意味着卸载及namespace核验完成。挂载命令超时或输出失败时终止并回收子进程，再允许清理退锁。无法回收的内核阻塞仍保持root单例占用，防止迟到挂载失去归属。

无线连接不获取此资源，现有原生媒体库保持相同内容。正常结束和App进程消失会触发socket结束；helper被强杀可能遗留临时挂载，后续固定恢复入口只清理本应用可验证的旧资源，未知挂载拒绝处理。遗留清理期间不启动RuntimeHelper的强制退出计时器，避免它绕过子进程回收；清理前后核验原租约，原六秒USB写入预算不重置。App八秒停止等待不代表内核阻塞的root子进程已退出。重启会清除临时挂载。

## 验证范围

回归覆盖活动模式变化、枚举替换、故障/角色/配置/供电变化、挂载归属和逃逸、启动取消及handoff竞争、迟到READY、真实子进程超时与输出异常回收、空发现有界恢复及故障时不上电。helper使用实际Android18 stubs编译并打包DEX035；完整相关测试、Lint、APK身份/签名/单DEX/ARMv7/载荷校验应按构建产物记录。

最终构建命令为`:shared:testDebugUnitTest :common:testDebugUnitTest :mobile:assembleGeelyUsb :mobile:lintGeelyUsb -PgeelyPerformanceStage=B -PgeelyWifiQuiet=true`。shared846项（3跳过）及common189项均零失败；Lint零Error/Fatal、6警告。APK产物验证通过同签名v1升级、API18、单DEX035与helper DEX035、用户态NCM、原生媒体库与已装1.2逐字节一致、无认证/固件载荷及主APK日志裁剪。完整结果在output同目录的`final-build.log`、`test-summary.json`、`apk-verification.json`。

今天用户无法配合，未安装新候选。尚待实车验证原始FD seek/show、挂载传播与卸载、原厂服务对EROFS的实际反应、App与helper异常结束，以及至少超过十分钟并多次重连的稳定性。当前只能交付修复候选，不能声称已经解决实际五分钟掉线。
