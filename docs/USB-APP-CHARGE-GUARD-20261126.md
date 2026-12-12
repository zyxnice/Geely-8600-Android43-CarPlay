# DiPlay 应用侧 USB 连接修复候选

> 本文记录 2026 年 11 月的车测。“原始 1.2”是[旧包 32](ROLLBACK-1.2-20261127.md)，12 月发布的 [1.2.0.59 正式版](RELEASE-59-20261212.md) 为 59。下文的装车状态和音量反馈仅对应当时的版本。

**后续源码候选36/1.2.4：** 用户要求导航音乐互不压低、正常USB目标改Host＋SDP；新候选已构建上传，当前ADB离线尚未装车。机制、限制、下载与新验证记录统一见[导航共存与SDP候选](NONDUCK-SDP-20261127.md)。下方35实车与旧CDP准备行为均按当时时间理解。

**23:36最新状态：** 原始1.2再次出现导航音量异常后，用户已要求切回1.2.3。已完成安装，并经授权恢复保存的原厂独立音频路由，实测媒体23/导航11及导航独立焦点，用户确认导航可单独调小、音乐正常。因此不能把下方暂时回退记录当作1.2.3独有音频回归的结论。见[音频排查记录](NAVIGATION-VOLUME-ROUTING-20261127.md)。本次Wi-Fi音频验证不扩写USB稳定性范围。

**23:12 后续结果：本候选已因导航音量异常回退。** 用户要求回到原始1.2，保留数据降级至32后确认“音量已恢复正常”。因此35不记为装车通过，下方十分钟结果仅限当时USB观察窗口，音量根因尚待定位。当前实装与回退证据见[回退记录](ROLLBACK-1.2-20261127.md)。

当前候选是 `1.2.3-USB-TEST` / versionCode `35`，包名沿用 `com.shihab.diplay.repair1.geely8600`。用户授权将修复放在 DiPlay 内，并允许修改原厂运行配置及装车测试。此候选不包含原厂 APK/ODEX 补丁。公开分发包不含认证资产，必须覆盖安装、保留已有数据；不要卸载或清数据后安装。

`DiPlay-8600-USB-app-fix-1.2.3-20261127-358377f01244.apk`（原链接于 2026-12-12 复核时返回 404），大小2,809,757字节，SHA-256为`358377f01244c72931c5abe6b651a40768525fa00a77ce895abb9952b304af30`。OSS上传、匿名完整下载及车机下载、已安装APK的hash均相同。2026-11-27 19:33:53覆盖安装，UID10036、原firstInstallTime及认证数据保留；用户随后确认CarPlay画面、触摸和声音正常。长测及停止/重连结果见后文，单次连接不能代替稳定性验收。

34历史包为7f9819185a52，11月26日因ADB离线未装车，11月27日19:17补装后进入配置6但保护报charge_app_namespace。33历史包为807087316042，11月26日20:16从车机直接OSS下载覆盖安装，初始连接未通过。各版本保持独立身份。

## 2026-11-27 跨进程只读修正

普通文件bind后再remount只读，在helper视图为ro，实际App及system_server视图仍为rw；35据此使用nonce专属4KiB tmpfs，写当前SDP/CDP后先将独立source文件系统整体设为只读，再bind固定charging_mode目标。superblock只读在各namespace共同生效，不remount父/data或/sys。解析mountinfo同时核验每挂载和superblock标志、source label、nonce、root与device；旧ext4覆盖仅兼容清理。

独立探针确认三个视图的写打开均返回EROFS，退出后无目标/source残留。源码回归先RED2，再GREEN；shared856项（3跳过）、common189项零失败，Lint零错误/6警告，实际API18 helper编译及DEX035、同签名升级、媒体库一致与无认证/固件载荷校验通过。独立review补齐仅writer视图残留时阻止Runtime配置写入的检查。正常清理按目标→source卸载，source绑定前崩溃遗留也按精确所有权回收。

35于19:34:15记录guard armed，App22792/helper23021/system_server3084的挂载一致，USB dev8保持配置6，父/data与/sys可写，供电normal power on、fault working fine。helper继续使用覆盖前原始sysfs FD读取真实模式；不能把shadow文件读回替代硬件证据。现场日志、测试、产物及OSS收据存放`D:/geely/output/usb-vehicle-test-20261127/`，不提交/公开原始日志。


本轮只读观察截至2026-11-27T19:45:18.717111+08:00，从首个保护样本2026-11-27T19:34:16.851051+08:00起持续661.9秒，共250个样本，最长采样间隔9.54秒。目标dev8/配置6及同一guard nonce保持，未采到角色/模式/供电/fault变化或采样错误，guard未退出，未记录FATAL异常。用户已确认画面、触摸、声音正常；末次Activity仍为CarPlayHostActivity。本窗口未观察到原厂setOTGDCP调用，故不宣称已实测拦截本次充电事件，更不能将一次超过十分钟的窗口等同所有掉线已修复。

用户明确正在行驶并要求只观察，未执行停止App、强杀helper、重连、拔插或重启。正常/异常结束的真正卸载与orphan回收、重复连接、冷启动及30分钟均保留待测；当前导航和guard继续由App自身会话持有。11月26日下方旧验证记录按当时版本理解。

## 现场原因

2026-11-26 两次成功建立 CarPlay 后约300秒发生断线。第二次记录显示：`UsbProtectProvider status=charging` → 原厂 KC2 observer 9 → `setOTGDCP` → USB 移除；Host角色与供电配置本身正常。随后原厂八秒定时器改回CDP仍未恢复枚举。普通充电通知触发的DCP切换与真正的过流保护应区分。

同日07:59:47的软件对照中，临时SDP并短暂重接供电后，07:59:50出现配置2、07:59:56进入配置6，证明该现场至少有一次无需拔插的软件恢复。证据在工作区外 `D:/geely/output/usb-recovery-20261126/`，不提交原厂产物和现场日志。

## 应用行为

连接前仍由既有准备逻辑先切Host、再设置CDP。实际空发现持续两秒后，仅在目标总线无任何下游设备、健康供电且配置明确时，允许每个恢复实例一次SDP与500ms供电重接。预算在启动前消耗；状态变化停止处理。34在任何下游枚举出现后保留SDP，包括配置2；只有总线仍为空才恢复CDP。后续prepare、Host准备期间的再次快照及回滚同样不覆盖后来到达设备的数据模式。角色/配置/供电已被新枚举接管时，回滚显式报告device-preserved，保留实际状态。已枚举SDP可直接继续发现，不为强制CDP再启动特权准备。

USBMUX选定配置6后、NCM打开前，DiPlay为这一枚举身份获取充电模式保护。独立root helper在覆盖前打开真实sysfs FD；以seek0重新读取驱动状态，并核验Host、供电、故障、总线号/设备号/VID/PID/完整描述符hash。使用只读bind覆盖固定的`charging_mode`写入口，拦住原厂通过该路径切DCP。父挂载必须保持可写，App、helper和system_server须看到同一只读覆盖。绝不把覆盖文件的内容当作真实硬件读回。

启动具有八秒绝对期限、私有可撤销lease和已accept socket取消；原厂Binder只负责短启动，全部标准FD脱离后后台helper通过鉴权socket保持生命周期。每秒心跳，五秒超时；会话退出、手机变化或状态异常即卸载。STOPPED意味着卸载及namespace核验完成。挂载命令超时或输出失败时终止并回收子进程，再允许清理退锁。无法回收的内核阻塞仍保持root单例占用，防止迟到挂载失去归属。

无线连接不获取此资源，现有原生媒体库保持相同内容。正常结束和App进程消失会触发socket结束；helper被强杀可能遗留临时挂载，后续固定恢复入口只清理本应用可验证的旧资源，未知挂载拒绝处理。遗留清理期间不启动RuntimeHelper的强制退出计时器，避免它绕过子进程回收；清理前后核验原租约，原六秒USB写入预算不重置。App八秒停止等待不代表内核阻塞的root子进程已退出。重启会清除临时挂载。

## 11月26日验证范围与历史限制

回归覆盖活动模式变化、枚举替换、故障/角色/配置/供电变化、挂载归属和逃逸、启动取消及handoff竞争、迟到READY、真实子进程超时与输出异常回收、空发现有界恢复及故障时不上电。helper使用实际Android18 stubs编译并打包DEX035；完整相关测试、Lint、APK身份/签名/单DEX/ARMv7/载荷校验应按构建产物记录。

最终构建命令为`:shared:testDebugUnitTest :common:testDebugUnitTest :mobile:assembleGeelyUsb :mobile:lintGeelyUsb -PgeelyPerformanceStage=B -PgeelyWifiQuiet=true`。34的shared850项（3跳过）及common189项均零失败；Lint零Error/Fatal、6警告。四项新增状态回归均先记录RED，修正后GREEN。APK产物验证通过同签名v1升级、API18、单DEX035与helper DEX035、用户态NCM、原生媒体库与已装1.2逐字节一致、无认证/固件载荷及主APK日志裁剪。34完整结果在`output/usb-vehicle-test-20261126/`的`build-1.2.2-final.log`、`test-summary-v34.json`、`apk-verification.json`。

20:16安装33后，App完成Host/CDP及SDP恢复，但初始重新枚举未进入配置6，guard没有启动。20:20现场顺序是Apple配置2出现→恢复写CDP→App vendor请求关闭→设备移除→原厂DCP，第一次移除早于DCP，不能反向归因。33的guard在配置6后才启动，因此初始转换窗口仍是未验证边界。

短时独立探针确认只读覆盖可拒绝原厂DCP写入、覆盖前FD仍可读取真实SDP，并验证了已知source的卸载。随后20:30出现独立pin_fault过流事件、observer0和power off，再移除设备；因此该对照不能证明SDP→CDP是唯一原因，也不能替代APK helper生命周期验收。20:34另有过流事件。停止App重试并清理探针挂载后，用户拔线，空口在严格守卫下一次恢复供电；20:39后复查为正常供电、健康fault、未充电。未绕过或禁用过流保护。

34已补修Runtime枚举所有权并构建上传，后因ADB离线未安装。尚待实车验证保留SDP后的初始连接、是否再报过流、真正guard的FD seek/show/namespace/卸载及App/helper异常结束，以及至少超过十分钟和多次重连。当前不能声称已经解决实际五分钟掉线。
