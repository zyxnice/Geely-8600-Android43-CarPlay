# 吉利 8600 维护仓库

## 安装与维护入口

- 2026-12-14 正式版及最近实装均为 [1.6.1.68](docs/RELEASE-68-20261214.md)，标签 `v1.6.1.68`，构建源码 `f2cff03`。与车测包同哈希时不重装。67 已验证滚轮短按、音量、长按和仪表确认。68 从 67 保留数据升级，车主确认原厂选台及先停电台回投屏后切歌正常。其他顺序、通话、Siri、冷启动和音画偏差待复测。
- 2026-12-12 历史正式版 [1.2.0.59](docs/RELEASE-59-20261212.md) 对应原包 59 / `1.2.26-AUDIO`，源码 `a0827f6`，版本脚本 `scripts/geely-audio-59.init.gradle`。已有相同哈希的 59 不重装。59 已从 54 保留数据升级，车主试车通过，55 至 58 未单独装车。抖音声音偏晚仍有反馈，冷启动重连待核实。
- 车主安装读 [AI-INSTALL](docs/AI-INSTALL.md)，更新读 [AI-UPDATE](docs/AI-UPDATE.md)，诊断读 [AI-TROUBLESHOOTING](docs/AI-TROUBLESHOOTING.md)。先核对停车、授权、设备和认证。升级前核对同包同签、开机热点默认行为和导航摘要存储范围。禁止因安装而清数据、删原车应用或自动改热点。
- 安装包入口统一维护在 [下载与校验](docs/DOWNLOADS.md)。发布前读[发布流程](docs/RELEASING.md)。正式版、预发布和最近实装单独记录，禁止依据 GitHub Latest 将车上高版本降级。临时 OSS 链接只在下载页维护。
- 统一使用 `主版本.次版本.修订号.构建号`。新构建只改 [mobile/geely-version.txt](mobile/geely-version.txt)，第四段即递增的 `versionCode`。用[发布流程](docs/RELEASING.md)区分源码开发版本和 GitHub 正式版。旧脚本仅在对应历史提交使用。59 的原标签 `v1.2.0`、附件和内部版本名不改。
- 换包时保持首页两行提示词地址不变。核对实际下载、包名、版本、哈希、签名和源码，再同步首页、CHANGELOG、AI 指南、安装、构建、测试及文档索引。实车记录按实测更新。

## 历史记录

以下版本与任务说明只对应各自日期。旧的“下一次测试”不作为新会话的操作指令。

- 2026-12-12 最近实装 54，55、56 未装车。当时计划测试 57 / 1.2.24-WAKE（源码 a0e6ea1，APK b558a6b28307），已上传 OSS。见 docs/RELEASE-57-20261212.md、docs/TESTING.md 和 scripts/geely-wake-57.init.gradle。沿用 56 的并行准备，57 唤醒等待接收的 iAP2 线程，主屏、隧道和重试按会话归属。按进程、attempt 和 gen 读取 displayed 的 totalMs，恢复看 lossToDisplayMs。queueToWriteUs 只到末片本地写完，不代表手机已收到。实车收益未知，抖音音画延迟未修复。以下为历史记录。

- 2026-12-12：最近实装 54（12 月 11 日），55 未装车，当时计划测试 56 / 1.2.23-PARALLEL（源码 eec0c7c，APK d9c1fd006b5b）。包已上传 OSS，见 docs/RELEASE-56-20261212.md 和 docs/TESTING.md。构建使用 scripts/geely-parallel-56.init.gradle。原厂热点准备、服务绑定和设备预读可并行，实际监听和蓝牙连接仍等热点就绪。按同一进程、attempt 和 gen 读取 displayed 的 totalMs，不能与 54 会话激活的 controllerAgeMs 直接比较。未装车前不推断实际提速或音画改善。以下为历史记录。

- 2026-12-10：54/1.2.21-WIFISTART测试包已由M5原生Fable实现，Windows构建验包、推送开发分支并上传OSS，尚未装车，车上仍52。APK0368f045616d，构建源67926c0、产品行为7303ddb、测试73c8649，M5最终文档820cc4f；见docs/RELEASE-54-20261210.md。只改vendor/jmdns三个文件：没遇到过冲突、没经过recover的新响应器按协议节奏探测（随机0–250毫秒、间隔250毫秒），主机上第二次宣告由创建后约5.0秒提前到约2.7秒。失去资格的标记必须在DNSStatefulObject的revertState里、放掉owner之前写，recover在cancelState之前写；第一版写在冲突处理末尾，被独立审查证明并发注册服务可绕过，禁止改回。最后一次探测到首次宣告的1秒、两次宣告间的1秒、主机未宣告时冲突/恢复后的1秒节奏、第10个探测任务起的1秒节奏、goodbye三轮1秒均不得压缩（主机已宣告时仍走上游快分支，未改）；回归InterfaceMdnsStartupTest（13项，含最后一次探测后观察窗内冲突；冲突和查询送入监听线程调用的入口，不经套接字接收）、InterfaceMdnsShutdownTest。M5主机shared1050/common594零失败、40跳过；Windows同1644项零失败、47跳过，startup13项0跳过，两端Lint0错误6警告。只有主机测量：响应器在蓝牙前创建，这段等待在车上是否与蓝牙/iAP2/手机入网重叠未知，禁止写成车上或冷启动快了X秒；不含音画修复。Windows单机真实组播对照首次应答约5.2秒→约2.8秒，同样不是车上数据。产品/测试/配方及实际APK独审已完成，无未关闭P1/P2；API18实际引用静态检查不代表Dalvik实车运行。InterfaceMdns*测试会真的发出mDNS报文，在Mac上会到达开发机局域网，只能用测试名字和_diplay-test类型，不得注册_airplay/_carplay类型。上游已有局限和改动清单见vendor/jmdns/README.md，证据见docs/aegis/work/2026-12-08-app-performance/90-evidence.md文末54一节，变更见docs/CHANGES-20261210.md。
- 2026-12-10：53/1.2.20-WIFILINK-AVDIAG已由M5原生Fable实现、Windows构建验包、推送开发分支并上传OSS；构建源51cdea5、产品e93d72c、APK e1b45720199d。Wi-Fi仅删除无用PTR和关闭线程尾等待，协议goodbye仍1秒；主机回归1631项零失败、Windows47跳过，Lint0错误6警告，实际APK/API18引用/资产签名独审通过。53未装车，本车仍52；52基础功能与60秒动态地图用户确认，iPhone抖音画面配车内声音仍晚，53仅增加音频时间线诊断、未修复音画。实际建链省秒数/冷启动收益未测。见docs/RELEASE-53-20261210.md。
- 固定车机装机偏好：沿用已确定的车机和已准备、验包完成的安装包，直接进入同包覆盖安装，不再重复安装前核对或确认；新目标不明或实际失败时再定位。用户2026-12-10已明确要求。

- 2026-12-10 52已装车（APK2adc4a62ac67）：画面/声音/触控及60秒地图拖动获用户确认；iPhone本机抖音画面＋车内喇叭声音仍明显晚，音画同步未通过，仅测抖音、无物理测量。根因未定位：手机为102/media提出audioLatencyMs1000，车机播放位置按软件估算比包到达晚约0.86–1.0秒（非声学测量），但一直丢弃音频控制端口的包，无法得知手机期望的出声时刻。同日用户改为Wi-Fi连接速度优先、音画同步随后。53/1.2.20-WIFILINK-AVDIAG源码候选（recipe scripts/geely-wifilink-avdiag-53.init.gradle，原暂定名AVTIMELINE已弃用）未构建未装车，含两类改动。Wi-Fi：vendor/jmdns内两处固定等待，close()在goodbye之后空等的1秒改为join监听线程（主机上约3.0秒降到约2.0秒，只作用于拆除/重试/重连，不作用于冷启动首次连接），调用方已给名字时跳过HostInfo的反向DNS查询；goodbye三轮及1秒间隔必须保持上游节奏（RFC6762第6节），曾缩到250毫秒的提交已被后一提交撤回，禁止再压缩；改动清单见vendor/jmdns/README.md，回归InterfaceMdnsShutdownTest、InterfaceMdnsHostNameLookupTest。只有主机测量，无任何现场日志覆盖无线连接开始，禁止写成车上快了X秒；探测/宣告约5秒节奏、超时、热点/5GHz、MFi、重连退避未动，USB建链提速未做。音画：只增加观测，airplay/AudioControlPackets.kt读取控制端口，原始行与feedback_timing行以audioStream序号对应并含端口和来源；不含修复。禁止在读到现场数值前改缓冲、起播、/info延迟宣告或给画面加延迟；包格式取自公开实现，须以现场原始字节为准。读法和现场建议见docs/aegis/work/2026-12-08-app-performance/90-evidence.md文末12月10日各节，变更见docs/CHANGES-20261210.md。

- 2026-12-09 52/1.2.19-NATIVEFIX源码候选在分支codex/native-repair-av-perf-20261209（起点43819d1），recipe scripts/geely-nativefix-52.init.gradle；M5产品代码f25f762、Windows构建源17fc4d1；已推送该开发分支，52 APK2adc4a62ac67已上传OSS并匿名下载校验，尚未装车。Windows shared1014/common593零失败、47跳过，Lint0错误6警告；实际包/API18引用与既有SDK守卫独审通过，仍不等于API18实车运行验收。发布入口docs/RELEASE-52-20261209.md；现场记录车上为51/1.2.18-PERF（APK55f32a8f13a7）。修复独立审查的取证存储等待、报告失败提示、按需预算采样、帧日志双目录预留与链接拒绝、音频抓取关闭、断开期间Host重建。音画两处：无线AAC feedback改报可听位置（media/PlaybackHeadRtpClock.kt的OutputPathLatency），主屏解码输出在显示队列估计为空时多提交前一张（media/VideoOutputPacing.kt、VideoOutputBatch.kt）；对照文件audio-raw-head-feedback.enabled、video-newest-output-only.enabled恢复51行为。两处实车效果均未验证，禁止写成口型或帧率已改善；现场两段数据为静态听歌。唯一工作记录docs/aegis/work/2026-12-08-app-performance，变更见docs/CHANGES-20261209.md。

- 2026-12-08最新实装49/1.2.16-STOCK5G，业务源c84ec54、APK4d2de0e4767b。集成75bb最新原生UI、无人值守取证及显式永久5GHz维护；原生状态149/40MHz已读回，但用户反馈49尚未连接CarPlay，未通过连接验收，随后ConnectBot离线。禁止把47音画触控通过或原厂方案旧验证外推49。当前事实入口docs/GEELY-8600-STATUS.md、变更快照docs/CHANGES-20261208.md，构建scripts/geely-stock-hotspot-49.init.gradle。用户要求2026-12-09在车旁恢复通道后补主要功能实机截图，尚未执行；现场就绪前不连接或操作车机，截图不触发热点恢复/重启。下方43/44等“当前”均为历史。

- 2026-12-01 当前实装44/1.2.12-AUTO（业务源3d44ac2，APK767ba58951e4），桌面名diplay、首页DiPlay 1.2.12。Boot/launcher恢复既有auto_connect与已选手机/保存transport；取消、返回及重复启动请求不自动重连。本轮无代理Open点击，已实车自动连接Wi-Fi并提交MAIN首帧，590→720保留会话；用户明确暂不重启，整机冷启动下次验证。scripts/geely-startup-44.init.gradle、docs/AUTO-CONNECT-44-20261201.md；旧43记录仍作为已验收布局基线。

- 2026-11-30 当前实装43/1.2.11-INPLACE（源6afd63a，APK9ecb73adc0e5），用户已确认此次界面验收通过；左侧USB/Wi-Fi总高度与右主卡对齐，标题及占位均移除。复现使用scripts/geely-inplace-43.init.gradle及docs/BUILD.md；发版边界见docs/RELEASE-43-20261130.md。下方旧版本实装状态为历史，不把此次UI验收扩写为USB稳定性通过。

- 2026-11-29 原位首页候选39/1.2.7-INPLACE：launcher/boot为持久CarPlayHostActivity，连接/失败/重试/取消/选机只更新右卡，真实当前MAIN画面且前台/无编辑遮挡才揭示；普通断开排空旧owner后复用首页，忙态禁止切换transport。用户主动设置次页返回原Host，后台/手动home/设置替换session不自动揭示。Windows shared878/common232零失败（shared3跳过）、lint0错误6既有警告、同签名/API18/DEX035/native16字节门通过；实车尚未安装39。此前实装38已被用户否定为两页UI，USB runtime_no_verified_response真因仍需停车取证，诊断消息改善不等于USB已修复。见docs/INPLACE-HOME-20261129.md及ADR-0015；不得自动恢复实车/107操作。

- 2026-11-28续接27日晚任务：用户要求导航/音乐互不压低并明确Host＋SDP。36/1.2.4候选已构建上传（SHAf36073532aef），shared869/common189零失败、shared3跳过，Lint0错误6警告，API18/DEX035/同签名/媒体so一致通过。音频NAV lease存续时保持MEDIA原gain，不能识别该期间其他CAN_DUCK来源；LOSS/-2仍mute。USB正常目标SDP，保留两次快照活动cfg6及未知CDP，仅已确认直接Apple配置2可转换；boot特定CDP与失败回滚仍保留原事实。见docs/NONDUCK-SDP-20261127.md。23:58 ADB离线，36未下载装车，实车仍35；需车机ConnectBot恢复及当前停车确认后继续实测，不把主机测试算实车通过。

- 2026-11-27 23:25用户反馈原始1.2导航仍过响，23:28已按明确指令切回1.2.3/35（SHA358377f01244），保留数据。查到原厂独立路由false、手动媒体3/导航11，导航不单独请求焦点；用户授权恢复原厂模式后读回true，实际音轨23/11及各自焦点验证通过，用户确认“导航能单独调小，音乐正常”。当前实装35＋原厂独立路由，提示音25/高级映射均false。此前32回退音量正常仅是当时反馈，不再将35判为独有音频回归。见docs/NAVIGATION-VOLUME-ROUTING-20261127.md；本次Wi-Fi音频验证不扩写USB长测。

- 2026-11-27 23:12 用户因1.2.3导航音量非常大要求回退，停车确认后已保留数据降级至原始1.2/version32，已装APK SHA90e6d065abf4与11月21日原包一致，UID10036/认证和设置保留。用户确认“音量已恢复正常”。35装车不能记为通过；当前实装基线为32，原USB修复源码保留，不继续自动试验。见docs/ROLLBACK-1.2-20261127.md；回退前后无guard挂载残留，音量根因及32长期USB稳定性未重新验收。

- 2026-11-27 装车34进入配置6但guard报charge_app_namespace，普通bind后remount只在helper只读、App/system_server仍rw。35/1.2.3改用nonce专属4KiB tmpfs先整体ro再bind目标，保留原sysfs FD、所有namespace/lease/心跳校验，退出目标→source卸载，source-only orphan按精确nonce label/root/device清理，writer单独残留覆盖阻止Runtime写入。先RED2后GREEN，shared856/common189零失败，Lint零错误6警告。最终APK358377f01244已从OSS装车，用户确认画面/触摸/声音正常；本轮超过十分钟只读观察无链路状态变化；用户行驶中，停止/重连/冷启动仍待测。远程接入事实现归D:/qoderworkspace/info/services/geely-adb-relay.md，不从旧临时目录恢复私钥。

- 2026-11-18 用户要求发布 1.1：当前发布标识为 1.1.0-H53-LOG / versionCode 30，界面标签 DiPlay 8600 1.1，标签 v1.1.0。功能沿用 461301e 合入的诊断版，不包含 CAP300；发布身份和实车待验证边界见 docs/RELEASE-1.1-20261118.md。旧 v1.0.0 保留，不把版本发布当作音画同步已修复。
- 2026-11-18 用户授权将 d8bd0fc23f75 诊断版合入 1.0 主线并推送。当前 geelyUsb 默认集成 H53 无线自动热点、默认无线连接、AAC 处理和诊断，身份为 0.2.10-H53-1.0-DIAG-LOG-20261118；合入说明见 docs/DIAGNOSTIC-INTEGRATION-20261118.md。蓝牙媒体隔离沿用 1.0 的目标 H53 无线会话覆盖，容量沿原有 MediaAudioBuffer 规划。CAP300 实车出现断音，属于失败试验记录。原 v1.0.0 发布包 fe2daa9ada75 继续作为历史验收基线，主线集成后的实车效果待验证。
- 2026-11-13最新用户验收：USB和Wi-Fi连接问题均已解决，当前版本定为1.0正式版（v1.0.0），应用代码da26e77、APK fe2daa9ada75。后续重点同时优化USB与Wi-Fi模式的画面、滑动和触控流畅度，保持连接及音乐功能。正式定位依据用户本次确认，不扩写未逐项测试的长期/异常场景；见docs/RELEASE-1.0-20261113.md。
- 蓝牙隔离修复仅作用于匹配H53的无线会话；此前AAC、缓冲、自动热点等试验已撤回。1.0沿用当前APK内容与签名，内部版本字段仍为0.2.10-H53-USB3-B；覆盖安装保留认证数据，Wi-Fi热点仍需手动开启。历史USB A与试验包身份分别保留。
- 2026-11-12版本称呼：A版本固定指Host＋CDP流畅稳定USB基线，源码3c6cc29、APK c0628c96dede；来自milestone/usb-smooth-userspace-ncm-20261108并已收录main。用户确认其他功能正常，CarPlay通道打开及连接建立耗时过长尚未优化完成。原始c51d09c源码快照、4c21旧包及workspace52均须按各自身份区分，不能仅凭分支名或版本号混用。
- 本 checkout 的构建、安装说明见 README.md、docs/BUILD.md、docs/INSTALL.md；工作区授权与 OSS 分发规则见 D:/geely/AGENTS.md。
- 专用包 com.shihab.diplay.repair1.geely8600，API18/C3ALFUS/06.03.08600.H53.00060；构建使用 Gradle wrapper 和 -PgeelyPerformanceStage=B，认证资产必须显式输入。
- HUD 生命周期参照 shared/src/main/java/com/shilapi/xcertplay/hud/GeelyHudTrialPolicy.kt 与 GeelyHudTrialOutput.kt；保持同一 owner、代次失效及清屏顺序。
- 固定特权桥参照 compat/GeelyUsbOemBridge.java、GeelyVpnConsentHelper.java；HUD独占控制已于2026-11-04撤销，不新增原车应用启用状态操作。
- 2026-11-26 用户明确要求把 USB 修复放入 DiPlay，允许修改原厂运行配置及装车测试。当前应用候选参照 compat/GeelyUsbChargeGuard/Helper/Policy/Mounts/Startup/Command，行为和待实车验收项见 docs/USB-APP-CHARGE-GUARD-20261126.md、ADR-0013。仅匹配的 H53 有线配置6获取保护，覆盖前打开原始sysfs FD读真实模式，会话内只读绑定阻止DCP写入；退出/断连/异常解除并确认。启动取消、命令回收、namespace与所有权验证不能省略。33已安装但初始重新枚举未通过；独立探针另记录过流关断，禁止将所有移除归因DCP。34/1.2.2-USB-TEST已构建上传，补齐空恢复结束、prepare两次快照、回滚及locallyReady对已枚举SDP设备的保留；总线为空才恢复CDP，后续ADB离线导致34尚未安装。连接前空发现允许每个Recovery实例一次SDP短供电恢复，Host→CDP顺序保留；此前“空发现不再自动断电”为历史行为。验证脚本 scripts/verify-geely-usb-charge-apk.py；原厂ODEX候选不参与APK构建。
- 2026-11-26 USB 五分钟掉线的固件侧修复候选参照 scripts/usb-charge-cdp/README.md、build_cdp_odex.py 和 test_cdp_odex.py。维护模式参照 scripts/iflytek-button-only/build_button_only_odex.py，复用其 DEX 表读取器；候选将原厂外接 OTG 自动 DCP 入口转交已有 CDP 实现，普通充电也使用 CDP，原厂另一 host 端口及过流处理保留。当前仅离线验证，Dalvik 加载与实车验收待完成；原厂产物继续存放仓库外。
- 2026-11-08 main已合入画面流畅里程碑与APP运行时Host＋CDP准备：用户态NCM（GEELY_KERNEL_NCM=false），GEELY_USB_RUNTIME_RECOVERY=true。实装c0628c96dede对应源码3c6cc29，用户确认验证后无明显大问题，见 docs/USB-HOST-CDP-ACCEPTANCE-20261108.md；不扩写首次成功率、冷启动和长期稳定性验收。准备入口与规则参照 compat/GeelyUsbRuntimeRecovery.java、GeelyUsbRuntimePolicy.java、GeelyUsbRuntimeHelper.java；已就绪不调用helper，空发现不再自动断电。
- 内核NCM备用代码的网卡事实归 transport/GeelyKernelNcmLink.kt，受限启用归 compat/GeelyKernelNcmPreparation.java、GeelyKernelNcmUpPolicy.java、GeelyKernelNcmUpHelper.java；复用现有固定桥/租约/API18编译方式，调用方参照 orchestration/CarPlayController.kt。该功能仅内核路径启用，当前用户态路径不启动内核网卡；不DOWN、不设IP/路由/DNS、不改默认/persist/ADB设置。见 docs/BUILD.md、ADR-0012与 docs/aegis/work/2026-11-08-smooth-usb-integration/20-checkpoint.md。
- 设置 UI 参照 common/src/main/java/com/shilapi/xcertplay/DiPlayActivity.kt；启动参照 BootReceiver.kt。
- HUD现行行为见 docs/GEELY-8600-HUD.md；ADR-0010已撤销，仅保留历史。
- 讯飞仅按键维护候选参照 scripts/iflytek-button-only/README.md、docs/IFLYTEK-BUTTON-ONLY-20261104.md 与 ADR-0011；不参与DiPlay构建。原厂APK/ODEX、反编译树、生成产物和现场日志不入库；当前仅按键验收未通过。源码归档或推送不授权再次操作车机，测试用户唤醒词时禁止同时自动触发语音入口。
- 验证：:shared:testDebugUnitTest :common:testDebugUnitTest :mobile:assembleGeelyUsb :mobile:assembleDebug；脚本 scripts/verify-geely-usb-apk.ps1 与 verify-geely-navigation-apk.ps1。HUD 显示与 USB 稳定性需实车单独验收。
- 2026-11-03 HUD 独占测试包已生成／分发，用户随后授权提交、推送并更新 GitHub 说明；不连接或安装到车机。沿用 audio-mix-rollback 9d2283914adc 的音频配置。

- 2026-11-04 用户要求撤销HUD独占模式，恢复5833883应用逻辑，保留HUD、音频、USB修复；同步提交推送说明，不连接或安装到车机。
