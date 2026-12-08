# 47 / 1.2.14-STOCK5G：原厂热点维护候选

2026-12-08 的最新情况：49 已装车，原生页面只读显示的 5GHz 状态已核对，但 CarPlay 重连没有通过；这一轮没有测试实际写入、重启或确认框的取消。完整身份和证据见[最近调整](CHANGES-20261208.md)。

本文按版本顺序记录，其中 47 刚准备好、尚未装车等说法对应当时的阶段。视觉基线是用户指定的 75bb 最新 Apple UI，集成基线 cdaf9a1 保留了 857 的原厂维护资料。原厂方案早先的实车测试结果，不能扩大为新 App 整条写入/恢复链路已经通过。

## 使用行为

设置→连接→原厂热点：进入/刷新只读取磁盘、事务及实际RF。永久启用、原厂恢复和实际可用的待重启入口均需有效停车确认。取消/Back/失活旧对话无动作；确认后由后台根事务完成或持久恢复owner接续，不因Activity退出粗暴中断。

AP关闭/未关联不是失败，不显示伪造频段。配置与实际运行分开；149l/0xd897按主149/中心151/40MHz识别。纯磁盘/RF不一致不凭空开放App重启能力。未知固件、文件或未确认writer保持只读。

不调整4G SIM路由/DNS，不改USB/音频/认证、既有取证或3,000,000,000字节日志硬上限。系统更新可能覆盖本修改。

## 构建

使用Gradle wrapper与已安装SDK，显式设置ANDROID_HOME/ANDROID_SDK_ROOT。源码测试包不需要认证资产；DIPLAY_AUTH_ASSETS_DIR必须未设置，空字符串不等于未设置。独立认证按既有BUILD流程提供授权本地输入，不入Git。

    python scripts/h53-stock-fiveghz/check_app_payload.py
    .\gradlew.bat :shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb -PgeelyPerformanceStage=B -PgeelyWifiQuiet=false --init-script scripts/geely-stock-hotspot-47.init.gradle --console=plain

新增helper单独针对android-18/android.jar编译并以min-api18生成DEX035。原USB/forensics helper任务保持不变；改脚本后审查并显式运行check_app_payload.py --update。

## 验证边界

- Java协议/状态与Binder测试覆盖取消、超时和迟到调用；未确认flight不提前释放。
- Consent测试覆盖正按钮至多一次、取消/失活旧回调和确认后生命周期边界。
- test_app_transaction.py在Linux/WSL root使用真实临时文件、metadata、短写、硬链接、rename与锁；mount/init/reboot是明确的硬件边界。
- test_app_state_flow.py调用实际维护函数与固定动作分支，覆盖恢复意图重入、原件孤立元数据、恢复后再次启用、真实重启能力及请求结果标记。普通/换行BusyBox df均验证。
- 真实71300字节原件仅作为任务私有输入验证Java变换，不入Git。
- OEM能力、App写入→新启动→本地失败恢复、原生UI交互和长期稳定性待停车现场。

    python scripts/h53-stock-fiveghz/verify_app_patch.py --original OEM_NETD_OUTSIDE_REPO
    python3 scripts/h53-stock-fiveghz/test_app_transaction.py -v
    python3 scripts/h53-stock-fiveghz/test_app_state_flow.py -v

后两项须在Linux/WSL root执行，普通用户会明确跳过；不能把跳过当作通过。Java差分探针只在独占临时目录生成类文件，不输出或保留OEM候选。

## 固定维护契约

Bridge仅由设置页显式调用，不接受外部Intent、任意shell或目标路径。仅支持SDK18 / C3ALFUS / 06.03.08600.H53.00060；通过既有OEM服务调用固定API18 helper。helper验证调用UID/PID、包名、boot ID、私有文件权限、nonce租约及三份脚本完整SHA。请求deadline以elapsedRealtime毫秒计，最大25秒；脚本只接收固定动词及已验证参数。

| 动作 | 前置条件 | 副作用与幂等 |
| --- | --- | --- |
| STATUS | 已知平台及固定桥可用 | 系统仅只读；可能准备App私有helper/租约。返回完整协议帧，否则不可写。 |
| ENABLE | 已知原件、可信维护目录/原件备份、共享锁可用、system只读、实际进程镜像与当前磁盘一致 | 先持久arm，再换netd、校验并请求完整重启。目标已满足且hook/事务/只读一致才幂等，不只比较文件SHA。 |
| RESTORE | 已知文件，且当前安装阶段具有实际可用的备份、恢复脚本及锁能力 | 受信中断态走本地reconcile；原件已运行且hook原件/只读时只协调必要元数据，不为同一hook强制remount。必要时一次完整重启。 |
| REBOOT | Root实读canReboot：可信目标、安装/收尾状态、运行镜像、hook、namespace与共享锁均符合 | 只请求整机重启，不重写netd。磁盘与RF不同本身不授予此能力。 |

STATUS的protocol=1完整帧分别给出disk、phase、install/boot、busy、recovery/recoverable、finalizing、canEnable/canRestore/canReboot、readonly、rf/ap/up；重复字段、缺失身份或不完整帧不成为已验证状态。RF主信道0/带宽0表示未知，20/40以MHz计；偏好值不参与系统成功判断。Result.snapshot为已解析状态或不可用诊断；成功写动作未读回时可为空。message只传稳定原因码，rebootRequested只证明请求已发出，不证明新启动或CarPlay通过。

确认框取消、Back、页面失活后的旧回调不会发写命令。确认后已arm事务由本地owner完成或安全回退，Activity退出不撤销已持久责任。Bridge超时/线程中断撤销预arm租约，flight仍保留至真实Binder返回；不能把客户端等待超时当子进程已退出。API18 Process.destroy可能SIGKILL，锁不按同boot死PID强清，存在未知晚写时保留证据并提示停车后用原车入口重启。

新启动guard最多90秒有界观察，需netd同一已知执行镜像/服务连续15次（间隔2秒）健康，才提交系统事务并撤临时hook。AP关闭、无手机或无互联网不触发无限重启；该结论不等于实际RF5GHz。自检失败先持久回退意图，再还原netd/hook，成功后最多一次自动重启；恢复失败保留现场且不自动重启。仅系统维护期运行guard，不新增常驻或开机自动切频服务。

## 本地验证记录

2026-12-08 Windows prepared代码：首轮完整shared958项/common448项，零失败/错误，分别6/30项既有跳过。REBOOT请求标记补齐后的完整复跑，common448项仍零失败，但shared出现一项既有GeelyForensicsCaptureTest.startRunsTheCheckThenTheDetachedLaunch波动（期望LAUNCHED，实际SKIPPED:bridge_busy）；失败证据保留，未修改既有取证业务或测试。其旧桥在done通知后释放flight，check→launch紧接调用存在时序窗口；本任务使用独立flight并先释放再通知。

随后仅重跑该旧类11项（2跳过）与本任务Policy14/Bridge3/Consent7，均零失败/错误；受影响Lint/assemble47通过。此为窄回归通过，不覆盖成“最后一次全量全绿”。完整Lint为0Error/6既有Warning，API18 helper编译与独立DEX035通过。最终47 APK为6,615,412字节，SHA-256为30fe5f2d81ad9c8fd1ab83598f536d561f8dd586516ce2fab5ce472555bb6a39；中间766c产物不作为交付身份。

WSL root最终transaction17项、state-flow13项均通过。真实私有0159原件对shipping Java执行，精确131字节差分、候选8f3d、逆变换逐字节、双向幂等、输入不变和损坏拒绝通过。宿主测试不模拟Android挂载/init/OEM Binder/实际重启，原生Gate2仍待停车现场；独立代码审查和APK精确验包由根线程另存证据。

## 根线程最终独立复核

最终源码冻结后，根线程单独完整复跑shared：958项，0失败/0错误、6项既有跳过，BUILD SUCCESSFUL。common完整回归采用已保留的第二轮全量结果：448项，0失败/0错误、30项既有跳过；其后窄跑覆盖了实时XML目录，故不以该目录冒充完整结果。分模块完整回归均通过，中间旧取证用例波动及失败XML继续原样保留，未扩范围修改。

根线程对最终30fe5f2d81ad APK独立核验：包名/47/1.2.14-STOCK5G/minSdk18、v1/v2签名及与最新UI同签名通过；78个既有受保护资产及native文件逐字节一致。仅增加本功能4项资产，主dex与helper均DEX035；实际构建后DEX的平台引用分别检查123/150项，无API18缺失引用，三份脚本与源码/内嵌SHA一致。新增24项单测、WSL root 17+13项及真实原件Java差分验证均通过；独立代码审查R3及最新UI原型Gate1通过。

本次交付仅为Windows本地prepared源码和测试APK，不含认证资产；Mac尚未同步，未Git push、未OSS上传、未安装或操作车机。原生UI Gate2、OEM执行、实际写入/新启动/失败恢复及长期CarPlay仍待停车验收，不以宿主验证替代。

## 恢复

显式维护时只迁移已知旧installer SHA，提供原manual-restore动词。旧独立APK.ready只认committed/manual-restored，不能声称其在所有中断phase可用；新App必须实读恢复数据、writer锁及重启能力。

终态/恢复意图先于撤hook持久化；metadata/rename/只读收尾失败不伪报完成。同boot未确认writer锁保留，可能需要停车后从原车入口重启再刷新。Gate2前不承诺任意掉电无条件恢复。

## 2026-12-08 装车与48缓存修复

用户确认停车、手机与ConnectBot就绪后，47已从OSS下载并核对完整SHA覆盖安装，保留UID10036及数据目录。原厂netd8f3d与恢复hook70c427不变、boot ID不变；用户确认47的CarPlay画面、声音及触控正常。此时最新原生设置可显示，但状态读取失败、写动作保持关闭。

实车两次直接logcat观察到私有runtime/dalvik-cache不存在，app_process在进入helper Java main前中止，OEM返回textBytes=0。新Bridge的prepare只创建runtime，遗漏VM所需子目录；既有ForensicsBridge.prepare已包含该准备。48只在本功能启动前补建App私有cache，检查规范路径、类型、owner和权限，不改root事务/热点/启动流程。新增真实临时目录回归覆盖冷目录创建、重入保留缓存、文件碰撞及路径别名拒绝。

复现48使用同一构建命令，将init改为scripts/geely-stock-hotspot-48.init.gradle：versionCode48、1.2.15-STOCK5G，47原包保留。48实际Dalvik启动/STATUS与原生交互需装车重新验证；不能由宿主回归推定。最新装车记录、精确APK身份及状态以任务唯一handoff-status.json所指现场receipt为准。

48装车后已确认helper进入main，缓存问题关闭；STATUS仍因旧BusyBox无stat及shell无裸printf失败，且Linux3.0不导出ns/mnt链接。49（scripts/geely-stock-hotspot-49.init.gradle，1.2.16-STOCK5G）按ADR-0018补充适配，保留元数据、同/system挂载、双侧RW写前检查及双侧RO收尾。新增legacy-platform测试不调用stat或裸printf，使用真实临时文件及明确mountinfo OS fixture。

49 shipping脚本在独立/data/local/tmp文件通过真实OEM只读STATUS：disk8f3d、phase committed、busy/recovery0、readonly1、rf149l0xd897/ap1/up1、canRestore1/canEnable0/canReboot0。该探针不改App私有脚本、不写/system或root维护目录，也不等同于正式App UI已验收。实际装车/取消与CarPlay结果继续绑定任务现场receipt。
