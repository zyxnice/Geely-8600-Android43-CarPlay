# 证据记录

环境：Mac（Darwin），JDK 25，Gradle wrapper `--offline`，`-PgeelyPerformanceStage=B -PgeelyWifiQuiet=false`。全部为主机结果，没有 H53 数据；主机耗时不换算成车机耗时。

## 基线

- `166e9b3` 上 `CarPlayCloseGateTest`、`AsyncDiagnosticLogTest`、`BoundedDiagnosticWriterTest`、`DiPlayGlassKitTest` 通过。
- 完整 `:shared:testDebugUnitTest` / `:common:testDebugUnitTest` 本批次尚未在 Mac 上跑；shared 两项 `/var`→`/private/var` 旧失败尚未与基线逐项核对。

## D1 清理门死局（已复现，未修复）

测试：`common/src/test/.../UncleanTeardownDeadEndReproTest.kt`，3 项通过（2 项复现 + 1 项干净对照）。走的是生产 `stopSessionInPlace`、`restartCarPlay`、`CarPlayBackgroundSession.stop`、`homeModel()`，控制器是真实 `CarPlayController`，其中一个资源拒绝关闭（与 `CarPlayCloseGateTest` 同一手法），所以 `teardownSucceeded=false`。

观察到的事实：

1. `stopSessionInPlace` 不干净：completion 从不执行；`CarPlayBackgroundSession.isStopping()` 永久为 true；`handshakeResetInProgress` 永久为 true；`DiPlaySessionService` 未被停止。
2. 此时 `homeModel()` 返回 `CONNECTING`，唯一按钮是“取消”，`transportEnabled=false`，标题和正文都不含“释放”。点击取消、再次 `stop`、`startConnection`、`switchHostTransport` 均无任何效果。
3. `restartCarPlay` 不干净：门保持关闭（未启动新控制器，正确），首页显示“重新打开 CarPlay”+ 取消；重试被同一标志拒绝；取消会再走一次 `stopSessionInPlace`，由于控制器结论已定格，仍不干净，于是进入第 1 条的永久状态。
4. 额外发现：`stopping` 与 `stopWaiters` 是进程级的，`CarPlayBackgroundSession.clear()` 不会复位。复现测试若不手动复位，会把死局带进同一 JVM 的后续测试。这说明新建 Activity 也解不开，修复时要有明确的复位属主。

根因假设（一句）：三条清理路径在不干净分支里只关门、不登记“未释放”状态也不回调，首页模型又没有对应分支，所以门没有任何可达的开门或退出路径。

尚未覆盖：清理“4 秒内没等到、稍后其实成功”的晚完成分支（需要可控的慢资源或超时缝，放到 S8）；真实触发频率只能实车统计。

## P1 日志轮转（已改）

- 改前事实（评估探针，真实 `SessionLogFile`）：稳态一次轮转同步拷贝 4,194,528 字节（7 个归档 + 当前文件逐个 `copyTo`）。
- 改后：`SessionLogRotationTest` 8 项通过。满槽轮转恰好 7 次 rename（先删最旧一个），全部成功，拷贝回退未执行，即搬运 0 字节日志内容。
- 保持不变：归档 7 个；`REPORT_NAMES` 顺序读出的行与写入序列完全一致（9,000 行跨多次轮转，无丢失、无重复）；4 线程并发各 2,500 行，总数与各自顺序都对；关闭后的行和 reset 被忽略。
- 失败行为：rename 全部被拒时回退到原来的拷贝，结果相同；中间一步被拒只该步拷贝；拷贝也失败时抛出，当前文件不被截断（`reset` 抛给调用方的 `runCatching`，`append` 内部吞掉并丢弃这一行，与改前一致）。
- 行为差异（有意）：归档中间有空槽时只移动空槽以下的文件，不再白白丢掉最旧的一个。无空槽时与改前完全相同。
- 容量记账：`LegacyProducers.logsBound` 按“一次轮转拷贝”计峰值，rename 路径峰值更低，回退路径与原来相同，上界仍然成立，未改。
- 改前实现没有用同一组测试重跑（带 rename 缝的测试在旧类上不能编译）；改前数字引用评估探针。
- 仍需实车：H53 eMMC 上一次轮转的真实耗时。

仍然同步写盘的位置（未改，S3b）：

- 音频渲染线程：`onAudioDiagnostic` 中除 `AAC:`、`Microphone:` 前缀之外的行（`CarPlayHostActivity.kt` `createMediaSink`）。
- 主线程：`appendLog` / `appendFileLog` → `sessionLog?.append`；`onCreate` 的 `initializeSessionLog()` → `reset()`；`onDestroy` 的 “Activity destroyed”。
- 轮转改成 rename 后，这些位置剩下的是每行一次 stat + 打开/追加/关闭，不再有 4.2 MB 拷贝。是否再异步化要先解决“已入队的行在 `close()` 后被丢弃”和有界队列丢最旧两件事，不能直接搬。

## P4 玻璃 light 模糊（已改）

- `DiPlayGlassBlurEquivalenceTest` 4 项通过；oracle 是 `166e9b3` 的 `blur`/`blurFixed`/`downsample` 原样拷贝（已用 diff 核对 `blurFixed` 主体一致）。
- 等价：10 种尺寸（含 1×1、1×7、7×1、小于模糊半径、奇数边）× 3 种图样，以及两张出厂底图 1920×590 / 1920×720，sharp/light/medium/heavy 四层逐字节一致。
- 取消：在第 1、2、h、h+1、1/3、1/2、倒数第 1、最后一个 blur 检查点取消，均在该检查点抛 `CancellationException`，之后没有再执行检查点。
- 工作量（同一 JVM、同一输入、线程分配计数）：1920×590 一次 `buildEnvironment` 分配 39,081,848 → 25,488,400 字节，少 13,593,448（即 w×h×3×4 的那块临时数组）。
- 既有 `DiPlayGlass*` 测试 12 个类全部通过（`DiPlayGlassCancelProbe` 2 项按设计跳过）。
- 仍需实车：H53 Dalvik 上的 GC/OOM 回退频率和首批玻璃耗时。

## P3 Picnic（已改构建定义）

- 同条件（LOG 构建）跑 `:mobile:mergeGeelyUsbJavaResource`，看合并后的 Java 资源 `base.jar`：改前 39 个文件 1,367,209 字节，含 `lowmcL1/L3/L5.bin.properties` 共 1,221,059 字节；改后 36 个文件 146,150 字节，Picnic 条目 0。
- `scripts/` 下没有门禁脚本引用这三个条目。
- 这是 R8 之前的中间产物，不是 APK。最终 APK 体积变化、门禁脚本结果由 Windows 实包确认。Mac 没有构建 APK。

## 未开始

P2 锁内 TRACE、P3 Media3/语言裁剪、P4 缓存键、诊断预算收口、四项新增（开机无线连接、帧率、音画同步、USB 建立）的定向调查、D1 原型与业务接入。

## P3 Geely 资源裁剪（第二批）

根因假设：API18 不会进入独立 Media3 播放器，但公共 manifest 将 Activity 作为 R8 保留根；依赖库的额外语言未按 App 自己的六语言列表过滤，造成不可用资源进入包体。

- 生产参照：Host:3989 以 SDK>=M 且 videoInCar 开启才 attach；CarPlayVideo.show 在 API<M 明确拒绝，使用字符串类名避免 API18 验证播放器类型。CarPlay 的实时 MediaCodec 渲染不依赖这个 Activity。
- 只在 geelyUsb manifest 移除 CarPlayVideoActivity；普通 debug/release 不变。只在对应 onVariants 设置 localeFilters 为 en、zh-rCN、ar、ru、es、uk，默认资源继续作为 fallback。
- 文档核对：Context7 无 9.3 索引，已读官方 API 页面并用本机 gradle-api-9.3.0.jar 的 javap 核验 ApplicationAndroidResources.getLocaleFilters(): SetProperty<String>。不使用已弃用的 resourceConfigurations。官方入口 https://developer.android.com/reference/tools/gradle-api/9.3/com/android/build/api/variant/ApplicationAndroidResources 。
- 模块资源/manifest 处理验证通过；未在 Mac 制作分发 APK，Media3 DEX 是否实际消除及六语言实包大小须由 Windows 最终构建确认，不能先报估算收益。

## D1 控制器晚终止（真实路径 RED → 修复）

根因假设：teardownSucceeded 在两秒 executor 等待后把 false 永久缓存，资源均已关闭但工作线程稍后终止也永远无法通过 awaitClosed；清理恢复不能只重复读取旧 false。

- 新有效测试 CarPlayCloseGateTest.lateExecutorTermination... 在真实 controller.executor 提交一个短期忽略中断的等待任务；close 等待返回 false，释放该任务并确认同一 executor terminated 后，awaitClosed(0) 仍 false。基线 RED 已复现。
- 最小修改在 Controller 清理属主：资源关闭结果单独记为 teardownResourcesClosed；只有 teardownComplete、资源成功、原 executor.isTerminated 三者同时成立才允许 awaitClosed 返回 true。关闭失败不会因 executor 终止变成成功，也不重试/忽略 USB guard 资源失败。
- 不新增 owner，不改变 USB lease/nonce/namespace；Host/D1 业务接入仍等 Gate1。Mac CarPlayCloseGateTest 4项与 UncleanTeardownDeadEndReproTest 3项回归通过；其中旧死局断言仍成立，不能称 D1 业务已修复。

## P2 事件写锁（第二批）

根因假设：sendCommand 已把最终 Log.i 放在 eventWriteLock 外，但 takeIfDue 仍在锁内枚举/拼接五项窗口统计字符串，给触控/控制共享锁增加无必要格式化工作。

- 真实调用链：sendTouch→sendHidReport→sendCommand→sendCommandLocked；sendRemoteControlMessage 也共享事件锁。保留每条 TRACE 的内容、时序、同步 listener 和 logcat；不关闭日志，不删重复行，不改事件加密/序列号/写入顺序。
- 当前基线 AirPlaySession.toHex 已转调 Bytes.toHexString 的直接 CharArray 编码（166e9b3 里已存在），不能重复算作本轮新优化。把 TRACE 全移到锁外将改变并发日志顺序；异步队列则引入丢行/关闭语义，本轮不实施。
- 本切片只在五秒窗口到期时复制固定三组5个Long计数，锁外再 format；每条事件TRACE语义保持。新增 snapshot 跨窗口回归覆盖后续record/reset不能改写旧窗口字段，字符串与原格式完整相同。
- 可证明工作量：锁内不再 joinToString/构造5个stage子串，取而代之固定15个Long复制。主机测试只验证正确性；不将其换算为 H53 触控提升百分比，TRACE本身成本仍待实车 TRACEUs/LOCK_WAITUs确认。

## 四项性能取证补充：缺口与最小改动

根因假设（证据缺口）：原 FPS overlay/VideoPipelineStats 数的是 releaseOutputBuffer(render=true) 提交，而 onSurfaceTextureUpdated 完全未计数，不能区分解码输出与 UI 纹理消费；现有状态日志只有墙钟时间，跨阶段对比受主线程调度及校时影响。

- 新增 TextureUpdateStats：当前 MAIN 已就绪且匹配当前 Texture 的回调只更新固定几个计数，每五秒一行 Surface 窗口；分别给 textureUpdates、decoder submissions、窗口ms、最长更新间隔。没有逐帧文件/队列，不修改FPS宣告或渲染策略；不是物理屏幕扫描/显示时间测量。
- Controller CONNECTION_DIAGNOSTIC 增加 controllerAgeMs 单调时钟年龄；状态转换加 previousStageObservedMs，明确是主线程观察窗口（包括调度延迟）。原有消息内容和阶段仍保留。
- 原有 audio stats 已提供 sampleRate、totalWrittenFrames、playbackHeadFrames、estimatedQueuedFrames、queue、maxWriteMs 等，可计算当前PCM队列估计。无线 AAC 另有 pcmQueuedMs/codec decode窗口、API18 underrun不可用说明和 PlaybackHeadRtpClock；本轮不增加每包日志、不砍300ms起播或容量、不加固定音画偏移。

## 开机到无线 CarPlay（独立结论）

- 基线/证据：BootReceiver 仅按用户已保存的 auto-start 启动 Host；Host.autoConnectSavedPhoneOnStartup 复用已保存transport和已选手机，取消标记 startupAutoConnectConsumed 跨recreate保留。requestStartupPrerequisites 依次处理实际缺少的位置/麦克风/无线权限。Controller.startMfi→startWireless→runWireless→原厂热点→Bluetooth/iAP2→AirPlay→MAIN 首帧。没有发现一个应无条件删除的启动sleep。原厂热点已区分 AlreadyEnabled 与 Enabled 并记录各自elapsedMs；Bluetooth连接及各阶段也有CONNECTION_DIAGNOSTIC。
- 可优化点与实际改动：P1轮转从同步拷贝4.2MB改rename，P4减少冷路径13.6/16.6MB请求量，属于启动共用工作削减；本切片为状态增加单调controllerAgeMs和previousStageObservedMs。权限、认证、热点准备和已选手机策略不绕过，不创建第二套auto-connect属主。
- 验证：Host既有启动单测与最终模块回归执行结果在后续汇总；单调阶段字段通过相关连接诊断测试编译/回归。没有冷启动实车时间数据。
- 实车待验：开机事件送达→Host创建→权限就绪→原厂热点→已配对手机/iAP2→认证/握手→MAIN提交→纹理更新，逐段按同attempt/run和controllerAgeMs对齐。比较休眠唤醒与冷启动，不能把Ready/总用时当作所有分段已加速。

## 真实解码/显示帧率（独立结论）

- 基线/证据：maxFPS默认60是协商上限；VideoDecoder queue.poll(5)同时承担异步codec drain，直接拉长等待可能增加尾帧延迟；B保留最新decoded output、250ms帧龄保护及参考链恢复。outputInfo原已复用。VideoPipelineStats包含QUEUE_AGE/INPUT_WAIT/CODEC_AGE/RECEIVE_TO_SUBMIT/SUBMIT_INTERVAL和decoded/rendered/superseded；FPS overlay计的是主Surface提交，并非显示屏实际扫描。
- 可优化点与实际改动：没有H53丢帧/发热证据时不提高maxFPS、不扩大queue、不移除帧龄保护。新Surface窗口补TextureView消费层，可与接收/解码/Surface提交计数交叉比较；固定状态、五秒一行，无逐帧分配列表。
- 验证：TextureUpdateStats有效测试覆盖独立计数、窗口清零、属主代次变化和提交计数回退。现有视频队列/恢复/输出测试在最终回归记录；主机不能证明H53更高fps。
- 实车待验：同一运动画面比较手机发送、rx、decoded、rendered、Surface窗口及overlay，记录queue龄与superseded。Texture更新仍不等于物理刷新/触控到光子的时延，不把新增计数当作性能提升。

## 音画同步与声音延迟（独立结论，USB/无线分别检查）

- 基线/证据：USB可走LPCM/AAC/软件Opus等原路径；无线H53 AAC只匹配media/payload102/双声道44.1k或48k，使用codec PTS→RTP映射和AudioTrack播放头反馈。MediaAudioBuffer默认起播300ms且有容量余量；重缓冲依据真实播放头进度，API18没有可用硬件underrun计数。视频时戳主要用于本机接收/codec龄，未找到可以无校准直接对齐音视频的固定偏移依据。
- 实际选择：保留AAC质量、300ms起播、容量、原厂导航/音乐独立音量与focus；不以砍buffer制造表面延迟下降。保留audio stats原有queue/maxWriteMs/播放头/PCM排队估计及无线AAC窗口，结合新Surface窗口观察是否在codec→Surface之间滞留。
- 验证：现有H53WirelessAacPlayback/MediaAudioBuffer/AudioBufferProgress/PlaybackHeadRtpClock相关用例在最终回归记录；无USB或无线实车音画差测量。
- 实车待验：两transport各做同一可见击打/声音片段；关联rx间隔、codec输入输出、PCM queuedMs、播放头推进、输出Surface间隔。播放头只是系统轨道已播放位置，不代表耳朵听到的物理时刻；没有实测偏移不能称同步已解决。

## USB 建立速度（独立结论）

- 基线/证据：GeelyUsbRuntimeRecovery.prepare 先检查guard允许、上一operation退出，再locallyReady；Host/SDP已就绪直接返回，根本不会进入helper的500ms供电稳定和250ms角色观察。recover-empty只在真实空发现持续2秒后、每Recovery一次；6秒deadline/8秒watchdog与50ms轮询用于真实模式准备/恢复，不是每次连接固定累加。Controller还需配置确认→枚举→NCM/VPN→iAP2/MFi→AirPlay，已有configuration ready、transition、阶段日志。
- 实际选择：没有重复准备的现场证据时保留locallyReady保护、供电稳定等待、lease/nonce/namespace/真实sysfs读取及回滚。新增Controller单调阶段时间有助区分枚举/VPN/iAP2/握手，未统一缩短超时。晚终止清理恢复修复只解决确认旧属主的可达性，不声称USB建链更快。
- 验证：既有USB runtime/policy及close gate回归在最终汇总；没有访问车机或执行prepare/helper探针。
- 实车待验：分别记录已Host/SDP就绪与冷启动需恢复的建立分段；只有真正发生的helper步骤计入耗时。USB首次成功率、充电保护解除和长测仍需停车验收。

## P1 剩余同步写入选择（保留语义）

真实类确认：BoundedDiagnosticWriter.enqueue在满64条时丢最旧；close仅停止接收并异步drain；SessionLogFile.close立即使append无效。直接把旧音频/主线程关键行放进它，会让原本同步已持久化的行因过载或target关闭消失。无界队列、等待UI/音频线程flush均不符合本目标。

本切片保留这些同步关键行，已实施rename轮转承担大拷贝削减；现有AAC/Microphone/connection异步路径保持原语义。剩余同步每行仍有打开/追加/关闭成本，待实车证实有影响再按完整持久化契约做独立切片；不把保留写成已经异步优化。

## P4 跨版本缓存键评估（保留）

当前目录键绑定FORMAT/KIT/versionCode/lastUpdateTime，内容key另含环境尺寸、变体/参数和输出尺寸；升级会失效，安全但有冷算。只移除安装身份会让底图/资源变更复用旧像素；仅对PNG文件hash也未覆盖渲染算法/所有参数与Android资源选择。完整安全方案需构建期生成且验证覆盖内容指纹，或在worker端加载后hash，但后者未避免冷解码且增大启动IO。此次没有收益/覆盖证据支持该扩展，保留键。32MiB全root、24MiB内存、5MiB写队列、末次IO取消均未动；无车时不把未来指纹方案写成已完成。

## S8 D1 接入与独立 P1 收紧（覆盖前述晚执行器结论）

独立审核指出289fc52的“旧资源成功快照＋晚isTerminated”可以错放行：USBMUX握手阻塞期间旧清理读到mux=null，worker稍后才发布真实USB资源。已撤回此放行，恢复teardownSucceeded在完整资源清理+有界executor等待结束时一次确认。executor超时后，即使后来终止仍保持BLOCKED；可退出，但不承诺再检查可恢复。前述289“晚执行器已解决”的范围结论撤销。

- 有效反例：CarPlayCloseGateTest.lateMuxHandshake... 通过受控USB driver边界运行真实Iap2UsbSession/Iap2UsbMuxHost.open与reader，延迟版本回包至旧Controller清理快照后，再执行相同open-then-publish边界（不执行其后的配对/MFi）。289源码重放（仅加只读teardownFinished供新测试编译）在真实晚mux仍存在时错误awaitClosed=true，测试RED。当前保守实现同反例GREEN；不是只用无资源任务证明。
- 另一个实际可恢复场景：真实location provider关闭慢于Host四秒等待，Controller尚未完成完整teardown。待资源关闭、完整结论最终成功后，检查回到idle，未新建controller；原先失败回调不会复活。最终资源失败和executor超时始终false。
- 进程级PendingClose保留原owner、controller及实际transport；停止等待者收到Boolean，DiPlayActivity只在true时继续切换/启动/重置。清理中无按钮，失败后主检查、次退出；原owner未释放不采纳快照/不建owner。重复stop、替换Activity、取消/代次、设置返回均使用同一门。
- recheck只调用awaitClosed(0)读结论，无阻塞关闭；仅Controller尚未得最终结论时由当前可见Host每秒读一次，销毁后撤销，最终失败停止观察。退出独立线程终止进程，不排在长teardown任务后、不承诺自动拉起或已验证USB释放。
- 六语言资源已接入；D1模型携带对应诊断上下文，pane保留打开/返回，不把重启iPhone作为该状态唯一建议。
- Gate2主机渲染直接由真实stopSessionInPlace/homeModel产生（生产Views），无手改按钮标签；两transport/状态/高度/模式/1.3字级/诊断，另补五种非中文大字代表图。第一次渲染失败是fixture在finally没idle停止回调，已定位并只修fixture；不是改产品来遮蔽状态。
- 自测正在最终扩大回归；没有H53/API18实际屏幕、资源释放、退出重开或实车连接验收。

## S9 统一诊断预算：真实文件回归（2026-12-09，Mac）

- 旧源码复现：DiagnosticLegacyBudgetReproTest以真实旧私有writeLegacyFile入口写同名报告，原证据被覆盖，1/1 RED（task/output/budget-red.log）；修复后无owner拒绝且原文件保留，GREEN。新runtime生产报告入口覆盖UTF-8中文/代理对/不完整代理项及同名新建，完整编码不截断。
- 唯一Store非驱逐reservation接管报告和逐setup音频；common拥有外层buffer及写/flush/close/revoke门。历史report/audio每次准入只读扫描（active actual+完整reservation保守双计），旧超限拒绝增长；外部分区完整promise与块大小、路径/只读/扫描未知均fail-closed。关闭失败保留债务/旧代，不释放后继续flush，不从旧writer借新代额度。
- ExternalDiagnosticOutputsTest 14项全部通过：历史超限不删除、6个并发报告/同type不同audioType原子准入、跨setup/session累计、stale外部空间快照、同名保护/UTF8/微小空文件和目录计费、payload边界/撤销晚写、关闭失败债务、open/write/flush失败partial、路径/链接/非目录/未知枚举、只读/未知/独立外分区、阻塞close、open与stop交错、目标较大block、真实AudioPacketCapture XCAUDIO1/512包原边界与provider缺失无回退。
- ForensicsRuntimeGenerationTest新增真实输出阻塞close用例：旧writer未确认时后继仅front ready、store未启动；释放后同一queued对象启动，旧provider拒绝，迟到写无权。新增真实生产报告入口后台经diskworker准入；UI线程拒绝准入，不递归扫描。
- 完整common 538项：56失败、36跳过。失败集中D1跨fixture残留，Windows固定7940684同样56失败，协调者正组织只读定位；S9所有7类邻近预算/导出/代次测试在本次完整运行均零失败。完整shared 962项：2失败4跳过，均GeelyStockHotspotBridgeTest的Mac /var→/private/var dalvik_cache_alias；未放宽路径安全。
- 库级lintDebug实际运行：common235错误191警告、shared18错误79警告，多为库缺宿主权限等；不宣称通过，也未改baseline或关闭检查。Geely宿主lint与Windows最终门另跑。完整日志和XML已保全task/output/budget-full-modules.log、budget-full-modules-results.zip。第一组邻近55项已在budget-regression.log通过；新增边界后在完整模块运行确认本片通过。
- 此轮没有车辆、安装、云或推送操作。预算是已知路径的计费准入上限；既有超限保留、其他App/系统写盘不保证；API29 MediaStore/任意SAF沿用原行为且不在API18保证内。计费为块/目录模型，非st_blocks实测。Java文件检查不声称能原子抵抗外部恶意父目录替换。

## S8两项独立规格缺口修补（2026-12-09）

- 真实RED：shutdown(false)建立PendingClose后加入两个stopWaiters，成功后结果为空；另两用例用真实location停止latch、旧Host完整pause/stop/destroy、新Host完整create/start/resume，分别在注册前/后放行资源，PendingClose仍残留。d1-spec-red.log/xml保全3条失败。
- 修复：shutdown成功释放与本批stop结果在同一UI事件内完成，先运行既有shutdown续程再结束加入的stop等待者，避免把旧回调带到后一次stop；失败仍false。onStart注册后立即读已有PendingClose，refresh同时处理“已成功”和“仍在完整清理中”；只接受原Controller.awaitClosed(0)，最终false/executor超时不放宽。
- GREEN：UncleanTeardownDeadEndReproTest 12/12，涵盖新成功/失败混合waiters、注册前/后成功恢复、不手工检查、原失败续程不复活；恢复后显式startConnection/startCarPlay真实构造新Controller，新Host成为owner且不同于旧Controller，随后真实关闭清理。完整Activity fixture需正常bootstrap ready，首次后置启动失败属于未准备认证fixture，已仅修fixture；未改生产认证。
- Windows独立S9固定946预算六类50/50及StorageReview8/8，共58项0fail/0skip（协调者提供app-perf-946a659-budget-windows.log、app-perf-946a659-storage-review-windows.log）。Mac固定946的mobile:lintGeelyUsb通过，12s；不是库级lint通过。
- 尚待：按只读顾问证据修两个旧fixture污染点；S9独立P2需把音频准入改不等待控制响应，队列限定32，报告保留后台有界等待；不把本次D1用例通过写成完整门通过。

## 两个旧fixture污染点（独立诊断后定向修复）

只读顾问报告APP-PERF-D1-FULLSUITE-DIAGNOSIS确认旧Startup反射Function0与当前Boolean契约失配，以及DisplaySize取消暂停清理任务却未确认PendingClose。仅迁移三处fixture为Boolean（补false不导航反例）；DisplaySize先真实close/await本fixture所有controller，再drain暂停任务、确认PendingClose、结束stop批次和清理sink，最后断言无残留。未改生产clear/store、未排除用例或加fork隔离。Mac三个fixture/消费者类42项全部通过；同次附加的音频预算忙worker反例按预期1项RED（43项仅该1失败），见async-budget-red-and-fixtures.log。完整模块仍待修异步准入后重跑。

## S9独立P2复核：音频异步准入与有界请求（2026-12-09）

- 真实RED：阻塞当前runtime实际disk worker（latch模拟既有慢incident），真实AudioPacketCapture构造在500ms内未返回；旧onAudio因此在listen/SETUP响应前等待。原日志async-budget-red-and-fixtures.log/xml保留。
- 修复：shared provider为request/onReady，当前runtime同一worker的32容量有界队列offer，不开线程、不排包。构造立刻返回，ready前包跳过并在开启/关闭汇总skippedBeforeAdmission，不承诺首包完整。ready/close同capture monitor；先close时晚ready在worker关已登记stream。无有效新代借额度；队列offer与worker最后drain通过内存门配对，避免退出后遗留已接受回调。
- 手动报告仍在后台线程有界等待2秒，音频不复用该等待。删除本片新增fd.sync，沿原flush/close契约，确认最外buffer/文件关闭才释放；不为预算在packet close增加物理同步。
- GREEN：ExternalDiagnosticOutputs15/15、RuntimeGeneration8/8，共23项，含忙worker不等待/先close晚ready、32入队第33拒绝、回调恰好一次/异常后关闭、header失败可见债务、旧代拒绝/阻塞close交接；同次仅D1质量新发现3条重入RED，其与本预算实现分开处理。见async-green-d1-reentry-red.log。

## S8质量复核：超时UI派发与晚成功重入（最终切片）

- 真实RED：完整Host生命周期注册observer，三条disconnect/restart/shutdown入口均用真实location latch超过四秒，暂停失败UI任务；先放行资源并确认Controller完整关闭，再派发UI。旧实现三个结果均expected[false]却[true]，复活原超时意图。原件async-green-d1-reentry-red.log、d1-reentry-red.xml保留。
- 最小修复在BackgroundSession.blockClose：先设置原PendingClose BLOCKED，再false结束失败stop批次与直接完成，最后changed通知。回调重入stop已看到BLOCKED且得到false；observer随后可确认原Controller成功回idle，但不能复活旧批次。最终失败/executor超时仍保门，没有修改clear/store或资源租约。
- 新鲜完整Mac回归：common549项，0失败36跳过；D1 15/15。shared962项仅2个已知Mac dalvik_cache_alias失败、4跳过；未放宽路径安全。mobile:lintGeelyUsb通过。命令/结果原件task/output/final-full-modules.log、final-full-modules-results.zip。全命令因shared两项失败返回失败，不能称整套命令成功。
- 仍待Windows最终全量/API18/签名/包体、独立质量/S9取消边界复验与真实H53验收。root另在Windows调查StartupRace的运行时发布/重放时序；本次Mac该类全过，不代替其独立证据。

## S9最终取消边界

满队列+result交付后中断的真实RED为writers=1 promised=8192（report-interrupt-red.log/xml），没有因暂时无写而当作已关闭。后台报告caller直接关闭已交付output，不向可拒绝业务队列提交必要close；未交付由abandoned握手在worker关闭。close失败记录原异常并保原adapter债务；不直接使用API19 Throwable.addSuppressed，保持API18引用边界。忙worker/满队列回归用真实consumer完成latch，避免poll后open前的queue-empty空窗。RuntimeGeneration9 + adapter15，共24项GREEN（report-interrupt-green.log），最终全量仍复跑。

## 启动重放与预算状态采样顺序

root在Windows固定f85全套及StartupRace单类均复现两条立即earlySignalsReplayed断言失败；root另核对166基线，RUNNING一直仅代表setup完成，front实际消费在后续loop。保留该语义，测试等真实consumer条件，原阶段/bundle/probe/无丢失全部断言不变，无固定sleep。生产loop先drain已缓冲故障事实，再处理optional输出请求/状态扫描；setup末已有采样后下次延后5秒，避免第一轮立刻重复扫描。Mac定向StartupRace3、RuntimeGeneration9、adapter15，共27项通过（startup-priority-regression.log）。Windows最终新鲜全套仍由协调者执行。

## 最终跨平台差异处理与Mac完整结果

Windows894取消回归在32callbacks的5秒等待处失败（caller已结束且IOException符合），Mac同方法0.541秒、Windows组合5.526秒；不能用Mac通过覆盖Windows。root只读jcmd三份有效样本持续RUNNABLE，位于FileSafety→reserve/producerPromise/strictSize，未采到refresh，故没有把重复状态scan宣称唯一根因，也不报告性能改善比例。只去掉audio每request finally的额外状态全扫，真实准入/floor扫描不动，状态由已有5秒tick更新。32callbacks用项目既有15秒有界consumer等待并在失败后报告remaining，仍必须全部完成与writer0；不是放宽quota/关闭门/SETUP500ms条件。

最后同源码Mac完整common550项，0失败0错误36跳过，Geely宿主lint通过（task/output/final-crossplatform-verification.log、final-crossplatform-results.zip）。shared源码自e5不再改变，此前同共享源码完整962项的2个Mac dalvik_cache_alias失败、4跳过保留；未把整套shared称为通过。最终Windows全量/API18/包体/同签名/native/helper与OSS由root在固定最终HEAD执行，结果Dtemp保全，不再引起MacHEAD漂移。实车功能/物理FPS/连接耗时/音画同步/USB长期稳定仍未验收。

## 43最终全量后的HostReveal测试隔离

root Windows43 common550中22失败40skip；shared962零失败6skip、Geely lint零错误。只读报告APP-PERF-43-FULLSUITE-DIAGNOSIS定位第4真实换手机shutdown后同SDK消费者失效，但单类7/7通过；未将22项直接判为产品回归。

本次确定RED：现有choosingAnotherPhone...在真实选择前将空闲Host teardown替换为PausedExecutorService，保留原业务断言与真实shutdown；旧After完成controllers.close/await后，新增“fixture cleanup must release its PendingClose”仍失败。host-reveal-fixture-red.log/xml为1测试1失败，明确不是Controller等待超时。未改生产源码。

最小修复只改该fixture After：Controller close/原2秒确认；Host真实单线程worker优雅shutdown+原2秒终止确认，Paused先runAll；worker完成后idle主线程发布completeClose，再处理可能recreate的新Host资源、销毁，最后才clear。断言pending/stopping/旧owner均无残留，保留受控暂停有效回归和全部原业务断言；不反射强清门、不取消未执行清理、不放宽production clear/store、不fork隔离。

Mac相邻41项0失败0错误0跳过（29s）：HostReveal7、HostStartup9、PmHostReady6、ManualHotspot4、UncleanTeardown15，原件host-reveal-fixture-green.log、host-reveal-fixture-green-results.zip。当前只证明确定窗口修好；原Windows22失败是否全部消除由root按原完整门验证，独立test review尚待，产品43及APK契约未变。

## 52 续接 A1：取证 runtime 对外部存储根的依赖（P1-1，2026-12-09，Mac）

测试：`common/src/test/.../forensics/ForensicsStorageWiringTest.kt`，7 项。全部经真实 `ForensicsRuntime.start`→`setUp`；根目录、挂载状态和应用外部目录由 `Environment`（Robolectric shadow）给出，空间与块大小来自 `StatFs`，报告走真实 `DiagnosticExportStore.saveLegacy`。没有用反射替换 `externalOutputs`、`producers` 或磁盘队列。

基线 `43819d1` 上的 RED（任务目录 `output/slice-a1/p1-red.log`、`p1-red.xml`）：7 项中 6 项失败。

- 卷不存在、根目录不可读、`Environment` 根本身是链接：`startupStatus` 为 `FAILED:IOException:SCAN_UNKNOWN:report_root`，本代退出，没有任何重试者。
- 挂载点存在但未挂载（可读空目录）：直接 `RUNNING`，外部历史按 0 计。这一条不是 runtime 退出，而是“未知当 0”。
- 运行中卷消失后停止：已打开的事件包留在 `.tmp-incident-*`，没有由属主提交。原因是 `metadata()` 里仅供说明的 `storeChargedBytes` 触发扫描并抛出。
- 运行中卷消失再回来、期间不停止：基线也通过（每次 reserve 重新扫描），作为保护项保留。

修复后的 GREEN（`output/slice-a1/p1-green.log`、`green-xml/`）：7 项全过。覆盖的事实：

- 等待期间本代仍是属主，hub 仍指向它的内存前端；计数后端的 `restoreDebts`/`privileged`/`capture`/`start` 都是 0，没有心跳线程，没有 Store，`files/forensics` 目录不存在；报告被拒且卷上没有新文件。
- 挂载后同一代进入 `RUNNING`：上述后端各恰好 1 次、心跳线程 1 个、Store 实例不变；挂载后才可见的旧报告被计入（`legacy_reports:actual=4096`）；等待期间缓冲的触发被回放并打开事件包；报告保存成功且写在卷根。
- 根别名：`Environment` 根是指向真实目录的链接时正常运行，报告写到真实目录；在根内放一个带报告前缀的链接后，reserve 与报告都被拒，链接目标内容未变；移除链接后恢复。
- 运行中失效：reserve 以 `SCAN_UNKNOWN` 拒绝，本代保持 `RUNNING`；停止后事件包已提交、无 `.tmp-`/`.incomplete`，抓包 `stop` 1 次、心跳 0；失效期间新启动的一代进入等待且没有第二次 `capture`；卷回来后继续，reserve 与报告恢复。
- 等待中 `stop()`：`CANCELLED_DURING_SETUP`，后端调用 0，hub 清空；下一代正常启动。

另加 `ForensicsStoreTest.anUnknownProducerScanRefusesEveryAdmissionAndIsNamedInDiagnosticsWithoutThrowing`：未知扫描下 `reserve` 拒绝、`checkOutsideBudget` 返回原因、`describe` 给出 `SCAN_UNKNOWN` 文本，恢复后三者正常。这一项依赖新增的 `describe`，在基线上不能编译，不算基线 RED。

夹具变化：`ForensicsRuntimeGenerationTest`、`StartupRaceTest`、`RuntimeDebtOrderTest`、`GeelyForensicsBackendsTest` 的 `@Before` 各加一行声明外部存储已挂载。Robolectric 默认状态是 `removed`，不声明时真实 runtime 会按新规则等待；原有断言一条未改。

回归：定向 14 个类 99 项 0 失败 0 跳过；最终源码完整 `:common:testDebugUnitTest` 558 项、0 失败、0 错误、36 跳过（51 最终为 550 项，本片新增 8 项），`:mobile:lintGeelyUsb` 通过（`output/slice-a1/common-full.log`、`common-full-summary.json`）。shared 未改动、未重跑。

未覆盖与限制：

- 没有 API18/H53 结果。H53 的 `EXTERNAL_STORAGE`、`/sdcard` 是否链接、开机挂载时序和 `Environment` 状态取值都未取证；主机上的 `Environment` 是 shadow。
- `StatFs` 对根目录失败（块大小未知）没有单独用例：Robolectric 的 `StatFs` shadow 块大小固定 4096。该条件与其他未知走同一个 `SCAN_UNKNOWN`→等待路径，路径本身已覆盖。
- 等待期间事实只在内存（4096 条，满后计数丢弃）；长时间等待会丢后到的事实。
- 通过门之后、`RUNNING` 之前再次失效时，应急日志、黑匣子、抓包按既有“启动时被拒”显示 SKIPPED，本代不重试这些部件。
- 外部应用目录下的音频抓取目录没有做根别名处理，别名 ROM 上仍被 `symlink_ancestor` 拒绝（与 51 相同）。
- 每次 reserve 现在多读几次 `Environment` 挂载状态（binder 调用），H53 上的耗时未测；P2-2 的周期扫描在 A3 处理。

## 52 续接 A1b：已挂载但应用外部目录不可知（A1 独立审查，2026-12-09，Mac）

来源：任务目录 `inputs/NATIVE-REPAIR-A1-INDEPENDENT-REVIEW.md`。审查没有跑 RED，复现由本片完成。

测试（加在 `ForensicsStorageWiringTest`，现共 9 项）：

- `aMountedVolumeWhoseAppDirectoryCannotBeNamedIsUnknownHistoryNotZero`：真实 `ForensicsRuntime.start`→`setUp`；传入一个 `ContextWrapper`，只让 `getExternalFilesDir` 的平台回答可控（null / 抛 `IllegalStateException` / 真实值），其余全部走真实应用上下文、`Environment` 与 `StatFs`。共享根已挂载，平台为本应用给出的外部目录下预置 `audio-captures`（一个 10,000 字节文件）与 `frame-trace`（一个 5,000 字节文件）。没有用反射替换 Store 或 producer。
- `producersBuiltWithoutTheAppDirectoryDoNotSeeItsHistory`：同一块磁盘，`LegacyProducers.of(files, external, …)` 计入 16,384 字节，`LegacyProducers.of(files, null, …)` 计入 0，说明 null 进入 producer 列表的代价。它描述的是 `LegacyProducers` 的既有行为，修复前后都通过，不算 RED。

RED（`ecbb4cb` 的产品代码，任务目录 `output/slice-a1b/red.log`、`red.xml`）：9 项 1 失败。平台回答为 null 时 `startupStatus` 是 `RUNNING`，producer 报告为 `audio_captures:actual=0`、`frame_trace:actual=0`，外部目录下 28,672 字节的既有历史没有进入预算，且列表里没有 `frame_trace_fallback`（内部目录被当成了活动路径）。

GREEN（`output/slice-a1b/green-target.log`）：forensics 包与 `DiagnosticExport*` 共 17 个类 136 项，0 失败 0 错误 0 跳过。新用例确认的事实：

- 回答为 null：`WAITING_STORAGE:SCAN_UNKNOWN:external_files_dir:unavailable`，没有 Store、`files/forensics` 不存在、后端调用 0、心跳 0，报告被拒。
- 回答改为抛错：下一次重试后状态为 `…external_files_dir:IllegalStateException`，仍然没有 Store 和后端调用，报告被拒。
- 回答恢复：同一代进入 `RUNNING`，债务恢复、抓包创建与启动各恰好 1 次、心跳 1 个；producer 报告含 `audio_captures:actual=16384` 与 `frame_trace:actual=12288`（外部目录为活动路径），报告保存成功。

回归：本片改了 `ForensicsRuntime`，所以完整 `:common:testDebugUnitTest` 重跑一次：560 项、0 失败、0 错误、36 跳过（A1 为 558 项，本片新增 2 项），`:mobile:lintGeelyUsb` 通过（`output/slice-a1b/common-full.log`、`common-full-summary.json`）。shared 未改动、未重跑。

未覆盖与限制：

- 没有 H53 的 `getExternalFilesDir` 实际读数；API18 的真实实现（目录不存在且创建失败时返回 null）在主机上由 shadow 代替。
- 只读挂载且应用外部目录从未创建过的设备上，API18 会一直返回 null，52 会一直等待；这种情况下外部目录确实不存在，但本片不猜路径去证明它不存在。
- 本代启动后平台又答不出外部目录、`AndroidMediaSink` 退到内部 `frame-trace` 的情况没有改动，见 10-intent 的 A1b 说明。


## 52 续接 A2：报告保存失败的原因（P2-1，2026-12-09，Mac）

测试 `common/src/test/.../DiagnosticReportFailureReasonTest.kt`（6 项）：真实 `CarPlayHostActivity` 与 `DiPlayActivity`，调用各自真实的保存入口（Host 的 `saveConnectionReport`，设置页 API18 分支的 `chooseReportDestination`→`exportDiagnostics`），真实 `saveLegacy`、真实取证 runtime 与 Store。安排的只有平台：`Environment` 挂载状态、`StatFs` 空闲块、`Build.VERSION.SDK_INT` 置为 18（Robolectric 运行在 SDK 29，不置为 18 就走不到车机实际使用的根目录保存路径）。界面语言为简体中文。

RED（修复前产品代码，`output/slice-a2/red.log`、`red.xml`）：6 项全部失败，对话框实际内容如下。

- Host，未挂载：`保存失败：IOException`；Host，空间低于底线：`保存失败：IOException`。
- 设置页，历史报告超过 256MiB、runtime 未启动、runtime 还在等存储：三种情况都是“无法保存报告 / 用户存储根目录不可用或不可写，请检查存储后重试。”
- 第六项检查七条原因文案在六种语言中存在且各不相同，修复前资源不存在。

GREEN（`output/slice-a2/green-target.log`、`green-ui.log`）：本类 6 项通过；连同 forensics 包、`DiagnosticExport*`、`DiagnosticLegacyBudgetReproTest` 共 19 个类 144 项，0 失败 0 错误 0 跳过。确认的事实：

- 五个场景的对话框标题都是“无法保存报告”，正文分别是存储未就绪、空间不足、诊断数据达到上限、诊断存储未运行、存储未就绪（runtime 等待中）对应的句子；标题和正文中不含 `Exception`、`SCAN_UNKNOWN`、`diagnostic_`、`QUOTA`、`LOW_SPACE`、路径分隔符等内部内容。
- 失败时卷上没有新报告；超限场景下旧报告原样保留。
- 属主层（`ForensicsStorageWiringTest.aRefusedReportCarriesItsKindFromTheOwnerAndKeepsTheDetailForLogs`）：无 runtime 为 `NOT_RUNNING`；等待存储为 `STORAGE_NOT_READY`；磁盘 worker 被另一项诊断工作占住超过 2 秒为 `BUSY`，且被放弃的请求没有创建文件；历史超限为 `LIMIT_REACHED`；卷低于底线为 `LOW_SPACE`；恢复后保存成功；停止后为“稍后重试”或“未运行”。每个异常的 `message` 保留原始明细。这一项依赖新增类型，在修复前不能编译，不算 RED。

回归：完整 `:common:testDebugUnitTest` 567 项、0 失败、0 错误、36 跳过（A1b 为 560 项，本片新增 7 项），`:mobile:lintGeelyUsb` 通过（`output/slice-a2/common-full.log`、`common-full-summary.json`）。shared 未改动、未重跑。

未覆盖与限制：

- 没有真实渲染截图；六种语言的换行、阿拉伯语 RTL 观感和 API18 系统对话框样式待 Gate 2。西、俄、乌、阿四种译文由本会话撰写，没有母语者校对。
- API19 以上的选择位置与 Downloads 路径提示未改。
- “诊断正在记录”的判定是 2 秒内 worker 没有应答；H53 上事件记录实际占用 worker 的时长没有实测。


## 52 续接 A3：周期预算扫描（P2-2，2026-12-09，Mac）

测试 `common/src/test/.../forensics/BudgetScanFrequencyTest.kt`（3 项），真实 runtime、真实 Store 与 producer，计数来自 Store 自己新增的两个计数器。

修复前的测量（只加了计数器、定时采样仍在，`output/slice-a3/red-measure.log`、`red-measure.xml`）：

- `anIdleGenerationDoesNotWalkTheHistoryOnATimer` 失败：空闲 11.5 秒内 `producerScanPasses=4`、`rootScans=2`，即每 5 秒一次采样，每次 2 遍 producer 全量扫描加 1 次根目录递归扫描。
- 一次采样的主机开销（`costOfOneStatusSampleOnARepresentativeTree`）：取证根 40 个事件目录共 1000 个文件、共享根 2050 个条目（其中 50 份报告）、frame-trace 8 个文件、音频抓取 20 个文件时，约 34.8ms 墙钟、34.7ms 线程 CPU。这是 Mac 上的数字，只说明量级主要由条目数决定且是 CPU 加元数据调用；H53（FUSE 的共享存储、Dalvik、较慢的 CPU）上的实际值没有测量。

修复后（`output/slice-a3/green-target.log`）：同一用例空闲 11.5 秒 `producerScanPasses=0`、`rootScans=0`。`statusIsSampledWhenAskedAndEveryAdmissionStillScansFresh` 确认：新出现的历史由下一次 `reserve` 自己扫描到；卷变为未挂载时 `reserve` 立即拒绝，与状态文本无关；读取 `capabilities()` 后状态文本跟上新历史，并带采样年龄。forensics 包、`DiagnosticExport*`、报告原因与预算复现共 20 个类 147 项，0 失败 0 错误 0 跳过。

本片没有重跑完整 common：改动只在 forensics 包的 `ForensicsRuntime` 与 `ForensicsStore`，其使用者都在上述 20 个类内。完整模块在 A 段全部完成后统一再跑一次。

未覆盖与限制：H53 上一次采样的真实耗时和它对取证 worker 的占用没有数据；报告保存仍然在答复前做一次状态采样（原有行为），它是否会把保存推到 2 秒超时需要在车上看一次保存耗时。

## 52 续接 A1c：frame-trace 备用目录预留（复审 P1-FALLBACK，2026-12-09，Mac）

测试 `common/src/test/.../forensics/FrameTraceFallbackBudgetTest.kt`（4 项）：真实 `LegacyProducers.of`、真实 `ForensicsStore` 准入、真实目录；备用目录里的增长由 shared 模块真实的 `FrameTraceLog` 写入者产生（该类在 shared 内是 `internal`，测试按 JVM 类名构造它，喂事件直到它按自己的 8MiB 文件上限自行结束），其余文件按写入者的文件上限用同样大小的文件补到目录上限。

一次作废的运行：首版夹具在喂事件之前调用了 `awaitClosed(0)`，它是 `Thread.join(0)`，含义是无限等待，测试进程因此挂住，由协调者中止。这是测试夹具的错误，不是产品挂起；中止时的日志保留为 `output/slice-a1c/red-aborted-hung-fixture.log`，线程转储在 `output/TEST-WORKER-98117-*.txt`，它不算 RED 证据。夹具改为正数超时的有界等待，并在 `finally` 里关闭写入者、限时等它的线程结束；产品代码没有为此改动。

完整 RED（未修复的 `LegacyProducers`，`output/slice-a1c/red-complete.log`、`red-complete.xml`，4 项全部失败，用时不到 1 秒）：

- 外部目录已有 64MiB、Store 把剩余额度全部承诺出去之后，真实写入者在内部备用目录写出 8,388,479 字节：`charged=276,828,160`，超过 `limit=268,435,456`。
- 额度配置为 3,000,000,000B、两个目录都写满时：`charged=3,067,112,960`，越过硬上限。
- 备用目录的上界为 0（期望两个目录各 67,145,728）。
- 外部目录与 files 是同一目录时出现两个 producer（期望一个）。

GREEN（`output/slice-a1c/green-target.log`、`green-xml/`）：本类 4 项通过；forensics 包、`DiagnosticExport*`、报告原因与预算复现共 21 个类 151 项，0 失败 0 错误 0 跳过。确认的事实：

- 同样的回退与写满过程后 `chargedBytes <= limit`，默认 256MiB 与 3,000,000,000B 两种额度都成立。
- 两个目录都有历史时各计一次、各带完整上界；512MiB 底线的扣除里包含两份承诺，空闲空间比“底线 + 全部承诺 + 本次请求”少 1 字节即以 `LOW_SPACE` 拒绝。
- 帧日志关闭时两个目录的上界都是 0，只计实际大小；没有外部目录、外部目录等于 files、或经 `.` 指向同一目录时只有一个 producer、一份承诺。
- 默认额度下、两份承诺都计入后，Store 仍能准入新的诊断。

未覆盖与限制：H53 上平台是否会在挂载后对 `getExternalFilesDir` 改答 null 没有现场事实；本片不依赖它是否发生。完整 common 在 A 段末尾统一再跑。

## 52 续接 A2b：A2 独立审查三项 P2（2026-12-09，Mac）

新增用例：`DiagnosticReportFailureReasonTest` 5 项（真实 Host 与设置页入口、真实 runtime 与 Store），`ExternalDiagnosticOutputsTest.unknownFreeSpaceIsNotReportedAsLowSpaceOnEitherVolume` 1 项（真实 Store 与 `ExternalDiagnosticOutputs`）。平台安排：一个只让 `StatFs` 的剩余空间读取失败、块大小照常回答的 shadow（生产读取者把读取失败变成 -1）；用一个慢的音频输出消费者占住磁盘 worker；在保存线程还在等待时销毁页面。

RED（修复前，`output/slice-a2b/red.log`、`red-xml/`）：27 项中 6 项失败。

- 属主：读不到目标卷剩余空间时类别是 `LOW_SPACE`（期望 `STORAGE_NOT_READY`）。
- Host 与设置页：读不到剩余空间时对话框是“可用存储空间不足。请清理车机存储后重试。”
- 设置页：worker 被音频输出占住时对话框是“诊断正在记录一次故障，请稍后重试。”
- Host 与设置页：保存线程等待期间销毁页面，之后保存以 `worker_timeout` 失败，日志里没有任何“diagnostic report not saved”记录。这两项在首次 RED 运行里由于我的用例在保存途中把模拟的 API 级别改回 29，保存线程可能走了另一条保存路径，证据不干净；用例改为全程保持 API 18 后，在未修复的两个入口文件上重跑（`red-logging-corrected-test.log`、`.xml`）：11 项中这 2 项失败，其余 9 项通过。以后者为这两项的 RED 证据。

GREEN（`output/slice-a2b/green-target.log`、`green-xml/`）：forensics 包、`DiagnosticExport*`、报告原因与预算复现共 21 个类 157 项，0 失败 0 错误 0 跳过。确认的事实：

- 读不到剩余空间：两个入口都显示“存储尚未就绪…”，卷上没有新报告；内部卷与目标卷两条路径在属主层都是 `STORAGE_NOT_READY`，没有文件、没有遗留预留，Store 记录仍含 `free_space_unknown`；已知不足在两条路径上仍是 `LOW_SPACE`，对应入口仍显示“空间不足”。
- 繁忙：对话框是“诊断任务正忙，请稍后重试。”，中文不含“故障/记录/事件”，英文不含 recording/event/incident。
- 页面销毁后失败：没有过期对话框，runtime 仍是同一代，日志恰好一条，含 `entry=host|settings`、`kind=BUSY`、`worker_timeout`，并带原始 `DiagnosticSaveException` 对象。

未覆盖与限制：队列满导致的繁忙与 worker 超时走同一类别和同一句话，界面层只测了超时这一种；真实渲染与六语言观感仍待 Gate 2；四种非中英文的“繁忙”译文未经母语者校对。

## 52 续接 A5：音频 capture 关闭路径（P3-2、P3-3，2026-12-09，Mac）

新增用例：`common/src/test/.../forensics/AudioCaptureCloseContentionTest.kt` 2 项，`ExternalDiagnosticOutputsTest.aFailedLastFlushStillClosesTheFileAndKeepsDebtAndGeneration` 1 项。

P3-2 的复现走生产链路：真实 `CarPlayMediaEngine.onAudio`（SETUP）建立三路音频流，真实 `airplay-audio-rx` 线程经回环 UDP 收到按会话密钥加密的 RTP 包，真实 `AudioPacketCapture` 的 512 包上限，真实 `onTeardown`，真实运行中的 `ForensicsRuntime`、它的 capture provider、Store 和外部输出。唯一的安排是让某一次历史扫描耗时变长（往 Store 的 producer 列表里加一个扫描时等待的 producer，相当于一块慢盘）；所有等待都有正数超时。capture 目录用应用外部目录：这台 Mac 的内部 files 目录在 `/var` 符号链接之后，生产的祖先检查会拒绝它，这是主机环境的事实，与车机无关。

RED（修复前，`output/slice-a5/red.log`、`red-xml/`，19 项中 2 项失败）：

- 第三路流的准入扫描进行期间，音乐流到达包上限：接收线程在 3 秒内只交付了 540 包中的 511 包，即第 512 包的关闭把接收线程停住，后面的音频包不再送往解码；同一时间控制线程的 TEARDOWN 在 3 秒内没有返回。扫描结束后两者才继续。
- 最后一次 flush 失败（底层写入报 ENOSPC）后，底层文件的关闭次数是 0。

只改 `Writer.close()` 之后，P3-2 的用例通过，而 P3-3 的用例仍然是 0 次关闭；由此确认 `AudioPacketCapture.close()` 在 flush 抛错后不再调用 close，这一层也需要补。这次中间运行的日志被最终运行覆盖，没有单独保留。

GREEN（`output/slice-a5/green-target.log`、`green-xml/`）：forensics 包、`DiagnosticExport*`、报告原因与预算复现共 22 个类 160 项，0 失败 0 错误 0 跳过；shared 里音频与媒体引擎相关的 4 个类 10 项通过（`green-shared-audio.log`）。确认的事实：

- 扫描进行期间，接收线程把越过包上限之后的包照常交付，TEARDOWN 立即返回。
- capture 文件完整，恰好 512 条记录；全部关闭后 worker 归还预留，状态回到 `writers=0 promised=0`，Store 的计费不高于关闭之前。
- 同一路流重复 SETUP 六次后 TEARDOWN：六个文件都留在磁盘上，没有遗留的写入者或承诺，Store 只按这些文件的实际大小计费。
- flush 失败后底层文件恰好关闭一次；写入者仍在登记表，`closeFailure` 写明原因，预留仍然计费，撤销返回 false，之后的撤销不会再关第二次。
- 原有的关闭失败、撤销、迟到写入、并发准入等用例未改、全部通过。

未覆盖与限制：H53 上一次预算扫描实际多长没有现场数据（主机上约 35ms，Windows 主机测到过 526ms），所以这项修复在车上能减少多少音频停顿没有实测；51 的现场日志里也没有把某次音频间隙归因到 capture 关闭的证据。capture 只在用户打开音频抓包标记时存在，关闭时接收线程上仍有它自己文件的一次 flush 与 close（单个文件的 IO，不是扫描）。完整 common 与 shared 在 A 段末尾统一再跑。

## 52 续接 A1d：被链接的帧日志目录（A1c 复审新 P2，2026-12-09，Mac）

新增用例 `FrameTraceFallbackBudgetTest.aLinkedTraceDirectoryIsRefusedByTheScanNotMergedAway`：真实 `LegacyProducers.of`、真实 `ForensicsStore`、磁盘上真实的符号链接；四种布局（内部目录链接到外部、外部目录链接到内部，各分帧日志开与关）。

RED（A1c 的去重，`output/slice-a1d/red.log`、`red.xml`，5 项中 1 项失败）：内部 `files/frame-trace` 链接到带一个 8MiB 历史文件的 `external/frame-trace` 时，Store 准入了新的预留（`charged=76,083,200`），没有任何拒绝。

GREEN（`output/slice-a1d/green-target.log`、`green-xml/`）：本类 5 项通过；forensics 包、`DiagnosticExport*`、报告原因与预算复现共 22 个类 161 项，0 失败 0 错误 0 跳过。确认的事实：

- 四种布局下两个 producer 都在，Store 以 `SCAN_UNKNOWN:symlink:frame-trace` 拒绝，被链接的历史文件原样保留。

更正（A1d 复审 P3，2026-12-09，M5）：本节原先写“修复后拒绝发生得更早，在 Store 初始化的第一次严格扫描就抛出”，这是错的。`ForensicsStore.initialize()` 只创建和检查目录，不扫描 producer；拒绝发生在 `reserve` 自己的扫描里，结果是 `STORE_UNAVAILABLE` 加具名原因。我当时看到的异常来自用例自己：`assertNull` 的失败消息里插值了 `store.chargedBytes()`，它也是一次扫描，在这个布局下先抛了异常，被包住整段的 `catch` 接住并标成了“初始化”。结果是那一版 GREEN 里“没有准入”的 `assertNull` 实际没有执行到，当时通过靠的是后面的具名原因和 producer 个数两条断言。产品修复本身和最初的 RED（旧去重下确实准入了预留）不受影响。

用例已改：断言消息不再读取 Store 的计费，去掉外层 `catch`，`reserve` 的结果依次断言“没有预留”“`STORE_UNAVAILABLE`”“具名链接原因”，四种布局照旧。改后的用例对着 A1c 的旧去重重跑一次（只临时去掉 `sameDirectory` 里的链接判断，跑完恢复），失败在 `assertNull` 本身：`nothing is admitted while a trace directory is a link, link=internal enabled=true expected null, but was:<Reservation…>`（`output/slice-a1d/red-p3-fixture-on-unfixed-dedup.log`、`.xml`）。恢复产品文件后本类 5 项与 `LegacyProducerBudgetTest` 共 13 项通过（`green-p3-fixture.log`、`green-p3-xml/`）。旧的 `red.log`、`green-target.log` 原样保留。
- A1c 的四项用例未改、全部通过：无外部目录、外部目录等于 files、经 `.` 到达时仍只有一个 producer 和一份上界；两个独立目录仍各有完整上界；关闭时为 0。

未覆盖与限制：去重在构造 producer 列表时判定一次；之后才被换成链接的目录由各自 producer 每次扫描时的 `strictSize` 拒绝，这条路径没有单独加用例。

## 52 续接 A4 / A6：断开期间重建的 Host 与被丢弃的请求（P3-1、P3-4，2026-12-09，Mac）

新增 `common/src/test/.../HostRebuildDuringReleaseTest.kt` 4 项。真实 `CarPlayHostActivity` 走完整生命周期（创建、启动、恢复、销毁、再建一个），真实 `CarPlayController` 与真实关闭门；只把清理线程池换成可暂停的，好在“请求断开”与“旧控制器关闭完成”之间插入重建。断言看的是替换 Host **实际显示**的卡片（最后一次绑定到视图上的模型），不是重新计算出来的模型。

RED（未修复的 Host，`output/slice-a4/red.log`、`red.xml`，当时的 3 项全部失败）：

- 从桌面重建：断开干净完成、门已释放、旧续程回报成功一次之后，替换 Host 仍显示“Ending the previous connection / Disconnecting”，没有任何按钮。
- 带传输请求启动的新实例：同样停在这张卡。
- 旧 Host 自己的重连（不是用户请求的断开）期间重建：替换 Host 同样停在这张卡。

第一次修法（收到关闭完成通知时立即重绘）在同一组用例上仍然失败：替换 Host 换成了“Connecting to iPhone / Opening CarPlay”，因为那一刻门还在报告停止中。改为等这一批 stop 结束后的通知再重绘。

GREEN（`output/slice-a4/green-target.log`、`green-rebuild.log`、`green-xml/`）：本类 4 项通过；连同 `UncleanTeardownDeadEndReproTest`（15）、`CarPlayCloseGateTest`（5）、`CarPlayHostDisplaySizeTest`（19）和四个 `Host*` 类共 9 个类 75 项，0 失败 0 错误 0 跳过（其中 74 项在加入 A6 刻画用例之前一起跑过，第 75 项随本类单独跑）。确认的事实：

- 请求的断开完成后，替换 Host 显示空闲首页，传输选择可用；它没有控制器，不是 owner，没有会话。
- 带传输请求启动的实例同样回到空闲首页，不停在空转的“连接中”，也不自行连接。
- 旧 Host 的重连：替换 Host 不再显示“正在断开”，没有开始任何连接；旧 Host 的续程照旧跑完。它之后能否起新的连接栈取决于它自己的前置条件，本用例没有安排，也没有断言。
- A6 刻画用例（修复前后行为相同，不是 RED/GREEN）：断开窗口内的 USB 插入被丢弃，Host 不结束，已保存的传输选择不变，断开完成并再空转 5 秒后仍是空闲首页，没有新的控制器或会话。
- 既有的阻塞、复查、迟到清理、重入 stop 等 15 项用例未改、全部通过。

未覆盖与限制：全部是 Robolectric sdk 29 上的主机结果；H53 上语言切换、字体缩放等真实重建没有现场验证。替换 Host 的画面是否如预期需要 52 的实机 Gate 2。旧 Host 在自己已被销毁之后继续重连是既有设计（会话比界面活得久，由新 Host 接管），本片没有改它，也没有为它补用例。

## 52 续接 A5b：停止前最后的故障与已关闭采集的预留（A5 独立审查 P2，2026-12-09，M5）

从本节起主机是 M5（Mac17,16）。Gradle 命令沿用任务目录 `tools/gt.sh`，加了协调者提供的 init 脚本，它只把主机测试 JVM 的临时目录指到一个不经过 `/var` 别名的真实路径；产品的路径校验没有为此改动。

新增 `common/src/test/.../forensics/FinalFaultAfterClosedCaptureTest.kt` 2 项，`ExternalDiagnosticOutputsTest.releasingClosedPromisesNeverReleasesAnOpenOrUnconfirmedWriter` 1 项。

复现用真实运行中的 `ForensicsRuntime`、它的 Store、它的 capture provider 和真实 `AudioPacketCapture`（生产默认的 16MiB 承诺，写入 8 个包），产品对象没有被替换，也没有用反射改 Store 或输出适配器。预算收紧的方式是向同一个 Store 申请一笔合法的不可驱逐预留，留下不到 1MiB（记录器最小事件包的大小）。时序用平台安排：一个 `StatFs` shadow 让取证 worker 的某一次块大小读取等待（相当于文件系统慢了一下），worker 因此停在本轮“归还已关闭预留”之后、tick 之前的状态扫描里；这段时间内测试线程依次正常关闭 capture、发出一次故障、停止 runtime，然后放行。所有等待都有正数超时。

RED（修复前，`output/slice-a5b/red.log`、`red-xml/`）：2 项中 1 项失败。capture 已关闭并确认（状态为 `writers=0`、`promised` 不为 0），最后的故障被拒绝：`SKIPPED_NO_SPACE trigger=HANDLER_STALL refusal=QUOTA:charged=267911168 request=1048576 limit=268435456`，没有任何事件包。去掉修复那一行后又连跑 3 次（`red-repeat-1..3.log`），3 次都是同一失败，合计 4 次。

GREEN（`output/slice-a5b/green-target.log`、`green-xml/`）：forensics 包、`DiagnosticExport*`、报告原因与预算复现共 23 个类 164 项，0 失败 0 错误 0 跳过；新用例与 A5 真实链路用例另连跑 3 次（`green-repeat-1..3.log`）全部通过。确认的事实：

- 同样的时序下最后的故障开出并提交了一个完整的事件包（有 manifest，含这次触发），没有 `SKIPPED_NO_SPACE` 记录；capture 文件保留，按实际大小计费；另一笔预留自始至终没有被动过；总计费不超过额度。预算仍然紧张，这个事件包用的是记录器的最小额度而不是常规的 24MiB。
- 对照（修复前后都通过）：capture 还在写的时候停止，它的承诺没有被提前归还，最后的故障照旧因空间被拒绝并留下一条 `SKIPPED_NO_SPACE`，没有事件包；之后由撤销关闭这个写入者，承诺才归还。
- 属主层：一个正常关闭、一个关闭未确认、一个仍打开的三个写入者，`releaseClosed()` 只归还第一个的承诺（恰好一份，重复调用不再多还），其余两个的承诺和登记都在，`revokeAll()` 返回 false。

未覆盖与限制：关闭未确认的写入者在真实 runtime 停止路径上的表现没有新增用例，沿用既有的 `closeFailureRetainsDebtAndBlocksGenerationHandover` 与代次用例；真实磁盘上的关闭失败无法在主机上制造，只能用会失败的流代替。H53 上没有出现过这个时序的现场记录。

## 52 续接 B：51 实车日志的窗口内统计（2026-12-09）

脚本在任务目录 `tools/field51_stats.py`，输出 `output/slice-b/field51-window-stats.json`。两段日志各按自己的 JSON 起止时间裁切（设备日志时间与 `+08:00` 墙钟一致），完全相同的行在分析时去重；原始文件没有改动。

| | 65 秒窗口 | 地图标记 45 秒窗口 |
|---|---:|---:|
| 原始行 / 重复 / 窗口外 / 采用 | 460 / 28 / 29 / 173 | 348 / 22 / 47 / 105 |
| 应用进程（PID 10897）GC 次数，全部是 `GC_CONCURRENT` | 40 | 25 |
| GC 间隔中位数 | 1.67 秒 | 1.95 秒 |
| 每次回收量中位数 | 约 5.5MB | 约 5.5MB |
| 每次暂停（两段之和）中位 / p95 / 最大 | 16 / 27 / 39 ms | 15 / 22 / 24 ms |
| 暂停合计占窗口 | 1.1% | 0.9% |
| GC 从开始到结束合计占窗口 | 5.2% | 5.0% |

这些数字能说明的：应用在播放期间每秒约有 3MB 的短命对象被回收，大约每 1.7 到 2 秒有一次十几到三十几毫秒的全线程暂停，接近一到两帧。不能说明的：回收量不是某条调用路径的分配量，日志里没有分配归因；暂停与某一次具体的丢帧或音频间隙之间没有对应记录。窗口内的应用日志只有三类行（AAC 流事件、视频统计、视频管线统计），没有解密路径或逐层耗时的记录。

接收约 33 到 38 帧每秒、提交约 30 到 35 帧每秒、其中约一成已解码帧被 B 阶段的“只留最新输出”策略主动合并，这些沿用独立证据复核的数字。更正（见下方“晚间基线”一节）：用户关于“只是在听歌、画面基本静止”的确认说的是当晚另外采的两段（PID 4317），不是上表这两段早间窗口（PID 10897）；早间两段当时屏幕上是什么内容没有得到确认，“地图标记”只是采集时的标签。两组都不能当作持续运动画面的帧率依据。

## 52 续接 B1：回答手机的音频播放位置（2026-12-09，M5）

新增 `shared/src/test/.../media/AudibleFeedbackPositionTest.kt` 7 项、`AudibleFeedbackRendererTest.kt` 4 项，`common/src/test/.../HostAudioFeedbackSwitchTest.kt` 1 项；`CarPlayAudioStreamIsolationTest.feedbackUsesBoundPlaybackHeadAndHoldsWhileHeadIsUnchanged` 增加了对新诊断字段的断言，原有断言未动。

这个问题在主机上无法以“听到声音晚”的形式复现。能复现的是映射本身：给定平台对轨道报告的延迟，回答手机的采样是哪一个。`AudibleFeedbackPositionTest` 用生产的时钟、生产的延迟读取函数和一个真实的（Robolectric）`AudioTrack`，数字取 H53 的：48kHz、24,960 帧（520ms）的轨道。

RED（`output/slice-b1/red-raw-head.log`、`red-xml/`）：把时钟里“减去输出延迟”这一行换回 51 的行为（直接用原始播放头）后，7 项中 5 项失败。平台报告总延迟 620ms（缓冲 520ms + 输出通路 100ms）、混音器已取走 1 秒时，回答的采样是 1,048,000，比已出声的 1,043,200 早 4,800 帧，即 100ms；播放头刚动、还没有任何声音出来时已经在报告位置；RTP 断点在混音器跨过时就被跨过。51 的源码里没有这个参数，所以这不是在 51 原样代码上跑出的失败，而是同一行为在新接口下的失败。

GREEN（`output/slice-b1/green-target.log`、`green-xml-shared/`、`green-host-switch.log`、`green-xml-common/`）：shared 的 media 包、音频流与媒体引擎相关共 33 个类 189 项，0 失败 0 错误 0 跳过；common 3 个类 20 项通过。确认的事实：

- 时钟：回答的是播放头减去输出延迟后的位置；第一帧出声之前不报告位置；断点在听到时跨过；延迟读数变大时位置保持不后退，变小时立即前进；延迟为 0 时与原始播放头完全相同，两处 32 位回绕照旧成立。
- 读数取舍：不报、缓冲未知、不超过缓冲、超过 500ms 都得到 0 和具名原因。
- 真实渲染器（按既有 `WirelessAacCodecOwnershipTest` 的方式构造真实 `AudioRenderer`，走它自己的 PCM 写入和 feedback 来源）：报告的采样等于播放头减 4,800 帧，诊断里保留原始播放头和 `platform:100ms`；平台只报缓冲时与 51 相同；对照开关打开时与 51 相同，来源写 `off`。写这组用例时发现过一次夹具问题：我直接设置了轨道容量字段而没有走生产的初始化，第一次断点时延迟还是 0，位置因此被“只前进”规则卡住；改为调用生产的初始化函数后通过。生产路径在轨道建好、写入任何 PCM 之前就完成了这次读取。
- 媒体引擎：`sampleTime` 用渲染器给的可听位置，诊断行末尾带 `outputLatencyFrames` 和来源。
- Host：默认报告可听位置；内部或外部 files 目录下有 `audio-raw-head-feedback.enabled` 时报告原始播放头，文件不被消费。
- 既有的 `WirelessAacCodecOwnershipTest` 按 12 个参数查找渲染器的构造函数；第一版我给构造函数加了参数使它 5 项失败，改为构造后设置的属性，构造函数不变，该类未改、全部通过。

没有证明的、需要在车上确认的：

1. H53 的 `AudioTrack.getLatency()` 返回什么。读 `feedback_timing` 或 `track_plan` 行里的 `outputLatency=`：`platform:NNms` 表示采用了 NN 毫秒；`none`、`unreported`、`implausible` 表示这项改动在这台车上不起作用。
2. 手机收到更晚的位置后是否如预期把画面相应推后。协议里这个字段的含义来自对实现的阅读，没有抓包或苹果文档的印证。
3. 实际口型偏差的变化。需要同一段有明确节拍或口型的片段，用同一个外部设备同时拍屏幕和录音，分别在有、无 `audio-raw-head-feedback.enabled` 时各测几次。没有这个测量之前，不说音画同步已改善。
4. 外置功放或 DSP 的延迟不在平台报告里，这部分即使存在也没有被补偿。

## 52 续接 B1b：B1 独立审查的两项 P2（2026-12-09，M5）

审查报告和它的探针在任务 `inputs/b1-independent-review-20261209-bae46179a0d4`。探针用的是 B1 提交里未改动的时钟源码；我核对了它的输出与当时的代码一致，然后在真实渲染器上各写了复现。

RED，未改动的产品代码（`output/slice-b1b/red-unmodified-product.log`、`red-unmodified-xml/`，`AudibleFeedbackRendererTest` 7 项中新增的 3 项失败）。走的是真实 `AudioRenderer` 自己的 PCM 写入、自己的重缓冲判断（它真的把音轨暂停了）和自己的 feedback 来源，时间是真实时间：

- 写入 9,600 帧并全部被取走，渲染器暂停音轨，等 150 毫秒（输出通路 100 毫秒）：报告 1,004,800，应为 1,009,600。
- 同样停顿之后写入新的 RTP 段，播放头走了 2,400 帧：报告 1,007,200，即在旧段的尾部又往前走；应仍是旧段末端 1,009,600。
- 同一个音轨对象的容量从 24,960 帧变为 38,400 帧、总延迟从 620 变为 900 毫秒：报告 `platform:380ms`，应为 `platform:100ms`。

第一次运行时第一项失败在夹具上（音轨没有被暂停）：夹具绕过了建轨流程，没有设置建轨时记录的声道类别。补上之后才得到上面的产品失败。

修复后另做了一次变异检查（`red-mutation-no-time.log`、`red-mutation-xml/`）：把时钟里“经过的时间折算成帧”固定为 0，26 项中 9 项失败，包括新增的纯时钟用例 `AudibleFeedbackDrainTest` 8 项中的 5 项。第一次变异写法没有编译通过，换了写法；产品代码已恢复，源码里没有残留。

GREEN（`output/slice-b1b/green-target.log`、`green-xml/`、`green-repeat-1..3.log`）：shared 的 media 包、音频流隔离和媒体引擎共 34 个类 224 项，0 失败 0 错误 0 跳过；feedback 相关用例强制重跑 3 次都通过。确认的事实：

- 播放头停住后，报告的位置随时间走完尾段：50 毫秒时走了一半，100 毫秒时到末端，之后不管过多久都停在末端，不超过播放头。
- 长停顿后的新 RTP 段：新段的第一帧在播放头越过它一个延迟之后才被报告，此前一直是旧段末端。
- 停顿期间没有任何 feedback 时，靠渲染器暂停那一刻的读数也能得到同样结果；同一 RTP 段续上时相同。
- 停顿比输出通路短时，只按实际经过的时间计入。
- 播放头一直在走时，结果与 B1 逐项相同；延迟为 0 时时间不起作用。
- 容量变化：重建后仍是 `platform:100ms`；两次容量读数不一致时本次为 0 并写 `buffer_changing`，下一次读数稳定后恢复；容量读不到时为 0，报告的是原始播放头。
- B1 原有用例的断言没有改。夹具有两处随产品变化：建轨后的测量函数不再接收容量参数；需要精确数值的旧用例把渲染器的时间源固定住，避免主机卡顿时“经过的时间”被计入。两个从 RED 沿用下来的用例仍用真实时间。

复审（`inputs/b1b-independent-review-20261209-ad54de28cc7b`）的结论是两项 P2 在代码和主机范围内闭环，没有新的 P1/P2。它指出一个不升级的限制，这里照录：容量、总延迟、容量这三次读取不是底层音轨同一代次的原子快照，极窄的时间窗里两次容量可能都是旧值而总延迟已经是新的；现在的做法能发现读得到的变化并保守处理，不能说成绝对一致。

没有证明的：H53 上暂停后输出通路是否真的继续放完（厂商实现）；H53 会不会、何时重建底层音轨；这两处对实际口型的影响。它们都只在平台报告了大于 0 的输出延迟时才有作用。审查指出的另一点也保留：延迟读数变大时位置只是保持不退，一条 `platform:NNms` 不能当作那一刻已经平移了 NN 毫秒的证明。

## 52 续接 B：51 晚间基线与更正（2026-12-09，协调者采集）

原件在任务 `inputs/field51-evening-20261209-6b9589949d17`（31 个文件，归档 SHA256 `6b9589949d17…057f`，协调者已逐项校验），口径以其中的 `BASELINE-REPORT.md`、`USER-SCENARIO.json` 和协调者的更正说明为准。下面的数字取自协调者的 `SUMMARY-*.json`，不是我重新裁切的；原始日志没有改动。

| | 18:16:12—18:17:12 | 18:21:54—18:22:39 |
|---|---:|---:|
| 用户确认的场景 | 听歌，画面基本静止 | 听歌，没有操作 |
| 视频接收 / 提交帧率（完整报告样本的均值） | 28.2 / 25.2（11 个样本） | 31.2 / 28.6（仅 4 个样本） |
| 已解码 / 已提交 / 被退回 | 1546 / 1387 / 159 | 622 / 570 / 52 |
| AudioTrack 队列估计 | 330—501ms | 384—517ms |
| 音频写入错误 / 丢弃 | 0 / 0 | 0 / 0 |
| 本进程 GC 次数；两段暂停之和的均值 / 最大 | 32；29.3 / 65ms | 17；14.6 / 19ms |

读这张表要守的几条：两段都没有拖动地图，文件名里的 map-motion 是采集计划的标签；第二段视频统计有 25 秒没有报告，4 个样本不代表 45 秒，也不能据此说画面停过；65ms 是一次 GC 两个暂停阶段之和，不是一次连续暂停；队列毫秒数不含轨道以下的硬件通路，不等于音画偏差；只有一台手机，没有测到物理口型偏差。用户本轮的主观反馈是画面、音乐正常，没有断联。

这组数据对 B 的用处只有一处：在基本静止的画面下，被退回的已解码帧仍占一成左右（159/1546、52/622），与早间两段（17/168、19/189）一致。

## 52 续接 B2：同一轮两张已解码画面的取舍（2026-12-09，M5）

新增 `shared/src/main/.../media/VideoOutputPacing.kt`，`VideoOutputBatch` 增加可选的“前一张”槽位；测试新增 `VideoOutputPacingTest`（9 项）、`VideoOutputDrainPacingTest`（8 项），`VideoOutputBatchTest` 增加 6 项（原有 4 项未改），`common` 新增 `HostVideoOutputSwitchTest`（1 项）。

“画面不够顺”在主机上无法复现。能复现的是取舍本身：解码器一轮交出两张画面时，哪些被提交给 Surface。`VideoOutputDrainPacingTest` 按既有 `WirelessAacCodecOwnershipTest` 的方式构造真实的 `VideoDecoder`，调用它自己的输出循环，前面放一个按脚本出帧的解码器替身，记录每次 `releaseOutputBuffer(index, render)`。

RED（`output/slice-b2/red.log`、`red-xml/`）：51 的源码里没有这个接口，所以与 B1 一样，RED 是在新接口下把放行判断固定为“不放行”（即 51 的行为）得到的，不是在 51 原样代码上跑出的失败。30 项中 10 项失败；真实解码器上一轮两张的结果是 `[(3, 不渲染), (5, 渲染)]`，三张是 `[(1, 不渲染), (2, 不渲染), (3, 渲染)]`；每 10 帧有一对挨着到的 30 帧每秒序列，330 张已解码只提交 300 张。

GREEN（`output/slice-b2/green-target.log`、`green-xml/`、`green-media.log`、`green-xml-shared-media/`、`green-xml-common/`）：四个相关类 30 项通过；shared 的 media 包 31 个类 202 项、common 两个开关用例 2 项，0 失败 0 错误 0 跳过。中途有一次失败是我的用例把边界算错了（一对画面在提交后两个周期内被取完，我多加了两次提交之间的 0.2 毫秒），改的是用例，产品逻辑没有因此变化。确认的事实：

- 真实解码器：显示队列估计为空时，一轮两张按先旧后新都提交；紧接着的下一轮两张只提交最新的；一轮三张时最旧的仍然不渲染退回；前一张超过 250 毫秒不提交；没有刷新周期时与 51 逐项相同；配置缓冲和空的结束缓冲不渲染也不占画面的位置；一轮中途解码器被关闭时两张都不渲染退回，第三张不再从解码器取。
- 估计值：用 40 组随机种子，把各 2,000 轮随机间隔、每轮 1 到 3 张的输出放进真实的取舍逻辑，后面接一个“每次刷新按顺序取一张、刷新相位随机”的模拟显示。每次放行前一张时模拟队列都已经取空。这验证的是估计与它自己的假设一致，不是 H53 的合成器真的这样工作。
- 画面比显示来得快（60 帧每秒对 57Hz，十秒）时从不放行。
- 释放失败时不重试，也不再释放同一轮里的其他索引，交给解码器拆除，与原有约定一致。
- sink 只把刷新周期交给主屏解码器；HUD（类型 111）和主屏的镜像解码器得到 0；对照开关关闭时也是 0。
- Host：默认启用；内部或外部 files 目录下有 `video-newest-output-only.enabled` 时关闭，文件不被消费，与音频的开关互不影响。

没有证明的、需要在车上确认的：

1. H53 上 `pacePeriodUs=` 读到多少（预期约 17,543），`paced=` 是否出现，`superseded=` 是否相应下降。`paced` 一直是 0 只表示没有成功多提交过画面；它分不出是策略从未放行，还是放行之后被恢复边界、Surface 或关闭拒绝，要区分得另找证据。
2. 多提交的那张是否真的被显示出来。这取决于 H53 的合成器对这个 Surface 是逐张显示还是只留最新，日志里看不出来，需要高速拍屏或 SurfaceFlinger 的逐帧记录。
3. 画面是否更顺。需要同一段持续运动的内容（例如同一路线的地图拖动或同一段视频），在有、无 `video-newest-output-only.enabled` 时各录一次，比较呈现间隔的分布，而不是只看提交计数。现有四个窗口都不足以作为持续运动场景的验收证据：晚间两段经用户确认是静态听歌，早间两段的内容没有得到确认。
4. 触控到画面的延迟有没有可感知的变化。这项策略让一轮里最新的一张最多晚一个刷新周期，只在两张同轮到达且显示空闲时发生。
5. `OUTPUT_RELEASE` 的耗时有没有变长。逐张提交可能让解码器等 Surface 的空闲缓冲，主机上看不到。

## 52 续接 B2b：`paced` 计数与实际提交不一致（B2 独立审查 P2，2026-12-09，M5）

审查报告和探针在任务 `inputs/b2-independent-review-20261209-083b9288c1da`。结论核对属实：B2 在策略放行前一张的那一刻就计了 `paced`，而解码器自己的渲染门（恢复边界、Surface、关闭）在之后仍可能拒绝它。B2 的文档把这个数写成“多提交的前一张的数量”，两者不一致。播放行为本身没有问题，错的是用来在车上验收的计数。

RED（当前产品代码，`output/slice-b2b/red.log`、`red-xml/`，`VideoOutputDrainPacingTest` 11 项中新增的 3 项失败）。仍是真实 `VideoDecoder` 的输出循环加按脚本出帧的解码器替身：

- 软恢复期间，同一轮交出一张早于新关键帧的旧画面和关键帧本身：实际释放是 `[(1, 不渲染), (2, 渲染)]`，`paced` 却是 1。恢复状态用真实的 `VideoRecoveryPolicy` 建立，与审查探针的做法相同。
- 没有 Surface 时两张都不渲染，`paced` 是 1。
- 前一张的释放抛出异常，`paced` 是 1。

GREEN（`output/slice-b2b/green-target.log`、`green-xml/`）：shared 的 media 包 32 个类 220 项，0 失败 0 错误 0 跳过。计数移到释放之后：策略放行时只记下这张画面的身份，它真正以渲染方式释放成功才计 `paced`；被渲染门拒绝时计入 `superseded`（它确实是排在更新画面之后被不渲染退回的，与 51 的口径一致）；释放抛出异常时两个都不计。正常两张都提交的用例照旧通过，`paced` 为 1。中途一次失败是我的用例预期写错了：释放失败的那一轮没有任何画面到达 Surface，下一轮显示队列仍估计为空，两张都提交是对的；改的是用例。

复审（`inputs/b2b-independent-review-20261209-2050b489fa70`）在这次提交的固定快照上重跑了原来失败的探针和本类全部用例，12 项通过；结论是原 P2 和 P3 闭环，没有新的 P1/P2。它另外指出上一节一句关于 `paced` 为 0 的推断超出了新语义，已按其意见改写，产品没有再改。

这次修改不改变哪些画面被提交，只改变计数。车上读 `paced=` 时，它现在表示实际多交给 Surface 的画面数；它们是否被显示出来仍然要靠拍屏确认。

## 52 续接 B：接收路径的分配来源（只读核对，未改代码）

- 音频接收循环（`AudioStream.runData`）和帧日志（`FrameTraceLog`）已经复用缓冲，没有逐包分配的大对象。
- 视频接收（`ScreenStream`）每帧新建一个 128 字节的头、一个密文数组和一个明文数组。按早间窗口约 5,970kbps 算，密文加明文约每秒 1.5MB，是“每秒约 3MB 被回收”的一半左右。这是算术，不是测量。
- 解密的本地方法 `NativeChaCha.nativeOpen(key, nonce, aad, sealed, output)` 按整个数组收发，没有偏移和长度参数。要复用缓冲就得改 JNI 签名和本地库，本地库在受保护的 78 项之内，本轮不动。
- 其余一半没有来源。日志只有回收量，要归因需要在设备上开分配跟踪，主机做不到，也没有授权在车上做。

## 52 续接：A4 独立审查的结论（只读）

`NATIVE-REPAIR-A4-INDEPENDENT-REVIEW.md`（任务外的 windows-evidence 目录）没有提出 P1 或 P2。它保留的两项现场缺口与本记录一致：替换 Host 的实际画面需要 52 的实机 Gate 2；真实的新会话接管没有现场验证。

## 52 续接：最终源码上的完整主机检查（2026-12-09，M5）

在 B2b 提交的源码上（之后只有文档提交），一次调用跑完 shared、common 的全部单元测试和 Geely 变体的 lint，日志 `output/final/full-verification.log`，结果 XML 在 `output/final/full-xml-shared/`、`full-xml-common/`：

| | 类 | 用例 | 失败 | 错误 | 跳过 |
|---|---:|---:|---:|---:|---:|
| shared | 177 | 1014 | 0 | 0 | 4 |
| common | 94 | 593 | 0 | 0 | 36 |

lint：0 错误、6 条警告。此前在 B2 和 B1b 提交时各完整跑过一次（`output/final/b2-full-verification.log`：shared 176 个类 996 项；`b1b-full-verification.log`：shared 177 个类 1011 项；common 两次都是 94 个类 593 项），都是 0 失败。shared 逐次多出的 15 项和 3 项分别是 B1b 和 B2b 新增的用例。

带 52 的 recipe 处理 `geelyUsb` 清单（`output/final/recipe-52-manifest.log`），合并后的清单是 versionCode 52、versionName `1.2.19-NATIVEFIX`。没有执行打包任务，`mobile/build/outputs/apk` 不存在。

这些都是 M5 主机上的结果：Robolectric sdk 29，不是 API18 的 Dalvik，也不是 H53。跳过的用例没有逐项列出原因，数量与此前各次记录一致（shared 4、common 36）。没有 APK，所以签名、DEX 版本、受保护内容和包体都没有在这一侧核对。


## Windows 52 交付（2026-12-09）

M5 最终构建源 `17fc4d1` 已在 Windows 构建验包，shared1014/common593 零失败、47跳过，Lint零错误6警告；源码已推送对应开发分支，实际 APK `2adc4a62ac67` 已上传 OSS，匿名完整下载核验通过。完整身份、兼容性检查范围和待验项目见[52 发布记录](../../../RELEASE-52-20261209.md)。之后仅更新交付文档，不改变已构建产品。52 未装车；上述 M5 阶段的“未构建/未推送”按当时状态保留。

## 12 月 10 日：52 实车结果，以及“手机画面、车内声音”场景的取证（M5）

现场采集由 Windows 父任务完成并经私有通道传到 M5，放在任务目录 `inputs/field52-20261210-e125bde00884` 和 `inputs/field52-supplement-20261210-c408b0bdbd17`。M5 没有连接或操作车机。原始日志没有改动；统计时按时间和 PID 裁切，只在分析时去掉完全重复的行。

### 用户反馈和现场数字

52（APK `2adc4a62ac67`）覆盖安装成功。用户确认无线 CarPlay 的画面、声音、触控正常。

| 项目 | 结果 | 能说明什么 |
|---|---|---|
| 地图拖动缩放加音乐，07:38:02–07:39:02 | 用户确认画面流畅、音乐正常、无断联 | 主观通过 |
| 同一窗口 9 个完整的 5 秒统计 | 接收均值 34.122 fps，提交均值 32.278 fps；decoded 1536、rendered 1452、superseded 84、paced 53；刷新周期 17543 微秒 | B2 的策略在车上实际多提交了 53 张。这是软件提交计数，不是屏幕上的帧率；51 没有同场景数据，不能算提升比例；没有采到 Surface 纹理更新 |
| 音乐流反馈，07:39:36–07:39:48，7 条 | `outputLatencyFrames=7680`、`platform:160ms` | B1 的修正量被采用。160 毫秒是系统自报值，不是实测 |
| 手机本机视频的音画同步 | 未通过。“声音仍明显比画面晚”；画面在 iPhone 屏幕，声音在车内喇叭，App 是抖音 | 52 的音画目标没有达到。只测了抖音；没有外部拍摄，没有偏差数值 |

### 控制通道上实际收发的内容

第三段采集（07:44:54–07:45:14，428 行）带有控制连接的原始字节。用 `tools/field52_wire.py` 解出其中的 plist，以下是手机实际发出和收到的内容：

- 07:45:04.50 手机对音乐流发 SETUP：`type=102`、`audioType=media`、`audioFormat=0x800000`、`spf=1024`、`audioLatencyMs=1000`、`controlPort=56760`、`supportsHighAccuracyTimestamps=true`。
- 车机回应：`type=102`、`dataPort`、`controlPort`、`streamConnectionID`。没有延迟字段（没有 `audioLatencyMs`、`latencyMin`、`latencyMax`）。父任务另用 Python `plistlib` 解码了同一对原始报文（请求 234 字节、回应 138 字节，摘要在 `inputs/field52-wire-20261210-09ef32bef915`），字段与这里一致。这证明的是实际收发的字段，不说明手机或抖音用了哪一项。
- `/feedback` 约每 2 秒一次，请求体为空；回应每条流一项：`type`、`sampleRate=48000`、`streamConnectionID`、`timestamp`、`timestampRawNs`、`sampleTime`。相邻两次的 `timestamp` 之差与 `timestampRawNs` 之差一致。
- 新流的第一条反馈（07:45:05.32，播放位置还读不到）报的是 `sampleTime=0` 配当前时刻，而此时这个采样还没有响。51 的行为相同，影响未知，本轮没有改。

采集没有覆盖连接开始，所以日志里没有 `/info` 的实际响应。

### `/info` 的音频延迟宣告（代码序列化，不是抓包）

用生产的 `AirPlayInfoPlist.build` 和 `BplistCodec` 编码后再解码（输出在任务 `output/slice-c1/info-serialized-probe.txt`）：

- `audioLatencies` 共 9 项：100、100/`default`、100/`media`、100/`telephony`、100/`speechRecognition`、100/`alert`、101、101/`default`、102/`default`。输入、输出延迟全部是 0。
- `audioFormats` 里音乐流是 102/`media`；`audioLatencies` 里没有 102/`media`，也没有不带 `audioType` 的 102。

这说明车机向手机宣告的输出延迟是 0，并且没有针对实际使用的那条流的条目。手机是否使用这项宣告、找不到匹配项时怎么处理，没有证据。父任务给的公开资料里，有的原厂车机对 102/`media` 宣告了非零值，有的没有 102 条目；它们是别的车型，不能套到本车。

### 车机播放位置相对包到达的延迟（软件估算，不是声学测量）

`tools/feedback_latency.py` 从三段 52 日志的 `feedback_timing` 行算出（输出在 `output/slice-c1/field52-feedback-latency.jsonl`）。“到达到估算出声”指：以首包到达时刻加流内时间为基准，回答手机的那个采样落后多少。这个采样是音轨播放位置减去系统自报的 160 毫秒输出通路延迟，是软件对“已出声”的估计；没有麦克风或拍摄数据，喇叭的实际出声时刻没有测过。

| 流 | 样本数 | 到达到估算出声 | 最新已收到的采样领先估算出声的采样 |
|---|---|---|---|
| `79f3d2a770`（07:39:36 起） | 7 | 857–869 毫秒 | 597–853 毫秒 |
| `cf6c2e6e17`（至 07:44:59） | 10 | 877–890 毫秒 | 469–837 毫秒 |
| `e67fe9aac6`（07:45:04 新建） | 3 | 986–996 毫秒 | 661–885 毫秒 |

- “到达到估算出声”在一条流内稳定，流与流之间差约 130 毫秒：这个延迟是每条流起播过程留下的，不是按某个目标控制的。
- 最后一列随手机的发包节奏摆动。包大约每 400 毫秒到一批（`maxRxGapMs` 约 390），一批刚到时领先最多，约 0.84–0.89 秒。
- 新流起播：首包到达后 332 毫秒调用 `play()`，当时写入了 309 毫秒的数据；到 07:45:05.32（首包后 656 毫秒）一共只收到 18 个包（384 毫秒的声音）。按之后的播放位置倒推，稳定后的播放线比“一调用 `play()` 就连续播放”晚约 0.5 秒。日志里这条流没有 `rebuffer_begin`。原因没有查实，可能是第一批放完后等第二批时停顿过，也可能是这条输出通路的启动延迟。
- 稳定后音轨里约有 506 毫秒数据（容量 520 毫秒），包在队列里最长等了 304 毫秒。

对照手机提出的 1000 毫秒：如果手机在采样产生时发包、期望 1000 毫秒后出声，按上面的估算车机大约准时或略早。但手机可能提前或推后发包，现有日志无法知道，所以这只是估算。

### 这些数据回答不了的问题，以及为什么

要判断“车机晚了多少”，需要手机认为每个采样该在什么时候响。车机丢掉了手机发到音频控制端口的全部数据，没有其他来源。所以 10-intent 里的两种解释现在分不开。52 的 160 毫秒没有带来可感知的变化，与“抖音不按线路延迟推迟画面”相符，但也可能是手机不用反馈位置做对齐，不能据此下结论。

### C1：读取控制端口上的宣告（只观测）

复现，产品未改时（`output/slice-c1/red.log`）：`CarPlayAudioTimelineTest` 5 项全部失败。测试经真实的 `CarPlayMediaEngine.onAudio`、真实 UDP 端口和会话自己的 timing 端口时钟，向 SETUP 回应里的 `controlPort` 发包，再取 `onFeedback` 的诊断行；包到达了端口，诊断行里没有任何痕迹。

改动：

- `AudioStream.runControl` 把收到的包交给新增的 `AudioControlPackets`：计数；每种类型的前 2 个包、每条流最多 12 个，各记录一行（类型、长度、到达时刻、前 32 字节的十六进制）；类型 212 且长度不少于 20 字节的包按公开 AirPlay 接收端的格式读出“RTP 采样、手机时钟时刻、第二个 RTP 采样”，保留最新一个。
- `feedback_timing` 行末尾增加 `controlPackets`、`timeAnnouncements`；有宣告时再加 `announcedAheadOfFeedbackMs`（把宣告的采样按手机时钟推到当前时刻，减去回答手机的采样）、`announcedSecondAheadMs`、`phoneClock`、`phoneClockRttUs`、`announcedRxLagUs`、`announcedAgeMs` 和三个原始值。手机时钟还没同步时写 `phoneClock=unsynced`、`announcedAheadOfFeedbackMs=unknown`。
- 原始字节行带 `headHex=`，会被导出报告的过滤规则整行去掉，只留在 logcat。
- 播放、缓冲、发给手机的内容都没有变；没有新线程、开关或文件。只用到 API 18 已有的调用。

修复后：`CarPlayAudioTimelineTest` 5 项、`AudioControlPacketsTest` 6 项通过；`CarPlayAudioStreamIsolationTest` 原有断言只把行尾改成新的结尾。相关回归（shared 的 `airplay`、`media`、`forensics` 三个包 66 个类 379 项，common 的 `DiagnosticRedactorTest` 10 项）零失败。

完整主机检查（M5，日志和结果在 `output/slice-c1/final/`）：

- `:shared:testDebugUnitTest`：179 个类 1025 项，0 失败、0 错误、4 跳过。
- `:common:testDebugUnitTest`：94 个类 594 项，0 失败、0 错误、36 跳过。
- `:mobile:lintGeelyUsb`：0 错误、6 警告（与 52 相同）。

这些证明的是：车机能读到并如实记录控制端口上的包，换算在手机时钟上进行，RTP 回绕和异常包不会出错。没有证明的是：这部手机在 CarPlay 上是否发这种包、格式是否相同、两个采样各是什么含义。测试里的包是按公开实现构造的，不是本车抓到的。

### 需要父任务安排的现场读取（按价值排序，M5 不执行）

1. 不需要新包，用户自己就能做：同一次无线连接里，用 iPhone 自带的“照片”或 Safari 播放一段有人说话的视频，与抖音对比，各说一句“同步、晚一点、明显晚”。目的是分清楚晚的只是抖音，还是手机上的播放器都晚。
2. 需要装 53（要用户新的装车指令）：抖音视频连续播放时只读采集 logcat 至少 20 秒，不清缓冲，并且要包含这条音乐流开始后的头几秒（可以让用户暂停再继续，或切一次视频）。需要的标签是 `DiPlay-AAC` 和 `xcertplay-usb`。要看的字段：`Audio control type=102 audioStream=<n> … event=control_packet …` 各行（`audioStream` 与同一条流的 `feedback_timing` 行相同，行内还有 `audioType`、`streamConnectionID`、`localControlPort` 和来源 `from=`），以及 `feedback_timing` 行里的 `controlPackets`、`timeAnnouncements`、`announcedSecondAheadMs`、`announcedAheadOfFeedbackMs`、`announcedRxLagUs`、`phoneClock`。
3. 顺带，同样只读：一段覆盖 CarPlay 连接开始的 logcat，取 `/info` 那一次的 `airplay control tx wireHex=`，确认手机实际收到的延迟宣告。

第 2 项结果的读法：

| 现象 | 含义 | 下一步 |
|---|---|---|
| `timeAnnouncements=0`，但 `controlPackets` 大于 0 | 手机发了别的类型的包 | 按原始字节行确认格式后再解析，不猜 |
| `controlPackets=0` | 手机不在这个端口宣告时间线 | 这条路走不通，回到 `/info` 宣告和反馈语义 |
| `announcedSecondAheadMs` 约 1000 | 第一个采样是“现在该响的” | `announcedAheadOfFeedbackMs` 就是车机落后手机安排的毫秒数，正数为晚 |
| `announcedSecondAheadMs` 约 0 | 第一个采样是“现在发出的” | 落后量是 `announcedAheadOfFeedbackMs` 减 1000 |
| 落后量在正负几十毫秒内，而抖音仍明显晚（第 1 项里系统播放器同步） | 车机符合手机的安排，抖音没有补偿线路延迟 | 车机的时序改动无效；可选的只有低延迟流类型，需要单独决定 |
| 落后量明显为正 | 车机落后于手机的安排 | 按测到的数值让渲染器对齐宣告的时间，再测 |

`announcedRxLagUs` 应该是几毫秒到几十毫秒的正数。如果它是很大的数或负数，说明包里的时刻和 timing 端口不是同一个时钟，上面的落后量不能用。

## 12 月 10 日（二）：Wi-Fi 连接速度（M5，主机取证）

用户把顺序改为 Wi-Fi 连接速度优先。这一节的数字全部来自 M5 主机；没有任何现场日志覆盖无线连接的开始，车上的连接秒数没有测。原件在任务目录 `output/slice-w1/`、`output/slice-w2/`。

### 已确认的固定等待

用临时测试在回环地址上按 `CarPlayBonjour` 的调用方式创建、注册、关闭响应器，逐步计时（探针测试已删除，输出保留在 `slice-w1/jmdns-timing-probe.txt`）：

| 步骤 | 主机耗时 | 由什么决定 |
|---|---:|---|
| `JmDNS.create` | 7 毫秒 | 套接字和线程；另含一次反向查询，见 W2 |
| `registerService` 调用本身 | 0 毫秒 | 这个版本不等待宣告 |
| 服务进入可应答状态 | 创建后约 5.05 秒 | 库的定时器：探测和宣告各按 1 秒节奏 |
| `close()`，有服务 | 3.03 秒 | 库的定时器 |
| `close()`，没有服务 | 3.02 秒 | 同上 |

`close()` 的 3 秒分两段：三轮 goodbye（0、1、2 秒）占 2 秒，之后 `closeMulticastSocket` 的 `wait(1000)` 占 1 秒。第二段用另一个线程每 100 毫秒采样关闭线程的调用栈确认（`slice-w1/close-stack-probe.log`；那次采样是在试验性的 250 毫秒 goodbye 间隔下做的，所以前一段只有 0.5 秒）：前一段停在 `waitForCanceled`，随后整整 1 秒停在 `closeMulticastSocket` 的 `wait(1000)`。它的注释写的是“等待通知”，但在整个库里搜索，没有任何代码通知这个监视器（唯一的 `notifyAll` 在另一个对象 `ServiceInfoImpl` 上），所以只要进入这次等待就会等满 1 秒；主机上测到的每一次都进入了。

这次关闭在调用链上的位置：`CarPlayController.closeWirelessStack` 同步调用 `CarPlayBonjour.close()`，后者同步调用库的 `close()`。建链失败时先拆除再上报失败；重试和重连要等上一次拆除完成；Host 给整个拆除的时限是 4 秒，其中 mDNS 一项就占 3 秒。冷启动后的第一次连接没有旧响应器，`runWireless` 开头的 `closeWirelessStack()` 不会调用到它，所以这一项不在冷启动的路径上。

### W1：先失败、后修复

`InterfaceMdnsShutdownTest`（真实的库，回环地址，与 `CarPlayBonjour` 相同的调用：加监听、注册 `_airplay._tcp` 服务、关闭）：

第一版（已被取代，记录留作过程）：测试给整个 `close()` 定时长门槛。未改时 3 项失败，3026、3030、3029 毫秒（`slice-w1/red.log`）；把 goodbye 间隔改成 250 毫秒后仍失败，1520、1527、1535 毫秒（`green-1.log`），由此找到第二段等待；再把第二段改成 20 毫秒轮询后通过，约 0.52–0.55 秒（`green-2.log`）。这一版已提交。

协调方随后指出（任务目录 `inputs/M5-WIFI-20261210-RFC6762-GATE.md`）：RFC 6762 第 6 节要求同一条记录的两次组播至少相隔 1 秒，250 毫秒的例外只用于回应探测；第 10.1 节的 goodbye 是 TTL 为 0 的主动应答，适用同一限制。没有线上报文或手机行为的证据能支持缩短，这个意见成立。整段时长门槛本身也有问题：它只有压缩 goodbye 才能通过。

最终版：

- 恢复上游的 1 秒 goodbye 节奏（`DNSConstants`、`Canceler` 与上游相同）。
- 第二段改为对监听线程 `join(1000)` 并循环到线程结束。
- 测试改为分别断言三件事。一，goodbye 发了三轮，相邻两轮至少相隔 950 毫秒：响应器的状态每发完一轮前进一步（`CANCELING_1→2→3→CANCELED`），测试每 2 毫秒读一次这个状态并记下每一步的时刻。二，最后一轮发完到 `close()` 返回不超过 400 毫秒。三，`close()` 返回的那一刻监听线程已经不存活。
- 把 `JmDNSImpl.java` 临时换回上游版本跑（`red-v3.log`，结果 XML 在 `red-v3-xml/`）：3 项失败，都失败在第二件事上。三轮分别在约 3、1012、2018 毫秒发完，`close()` 在其后 1008、1010、1015 毫秒才返回。第三件事在上游也通过，它是“关闭门没有被削弱”的对照。
- 换回修改后（`green-v3.log`，XML 在 `green-v3-xml/`）：4 项通过，`close()` 约 2.02 秒。
- 反向检查（`mutation-250ms-goodbye.log`）：临时把 goodbye 间隔改成 250 毫秒，3 项失败在第一件事上（“第 1、2 轮相隔 249–256 毫秒”）。说明这组测试会拦住压缩节奏的改法。检查后已恢复。
- 中间一版只断言 goodbye 总共不少于 1900 毫秒（`red-v2.log`、`green-v2.log`），已被上面逐轮的版本取代。

状态前进发生在每轮 `send` 之后，所以上面的时刻是“已发送”的时刻；回环上组播不回送，报文本身没有在线上抓到。

独立审查（任务目录 `inputs/wifi-w1-review-20261210-9d5c5564db6a`）针对第一版提交给出一项 P2：goodbye 间隔 250 毫秒违反 RFC 6762 第 6 节，必须恢复。结论与上面的最终版一致。它另外指出的三点及处理：

- 第一版缺少 GREEN 的结果 XML：最终版的 RED、GREEN 的 XML 都保留了。
- `green-1.log` 名为 green 实际是失败的一次：是的，上文已按失败记录。
- 原注释“每次都等满 1 秒”说得过头：监听线程如果在检查之前已经结束，就不会进入那次等待。主机上测到的每一次都等满了；代码注释、库的说明和本文已改成这个说法。

与审查建议不同的一处：审查建议保留 20 毫秒轮询加 `isAlive()`；最终版用的是 `join(1000)` 加 `isAlive()` 循环。两者的出口条件相同（线程不再存活）；选 `join` 是因为它由线程结束本身唤醒，不需要新增一个调出来的常量。这一点需要复审确认。

关于 `join` 的安全性：上游注释说当年不能 `join` 是因为调用方持有监听线程需要的 IO 锁。按现在的源码，这个方法只有 `close()` 和 `__recover()` 两个调用方，前者不是同步方法，后者在自己新开的线程里运行，两者在这一点上都不持有库对象的监视器或 IO 锁；`CarPlayBonjour` 调用 `close()` 时只可能持有自己的 `lifecycleLock`，监听线程不使用它。这是读代码的结论，没有专门的并发测试。

### W2：先失败、后修复

`InterfaceMdnsHostNameLookupTest` 通过真实的 `JmDNS.create(数字地址, 名字)` 入口，用测试 JVM 的解析器提供者（`ReverseLookupWatch`，只对被观察的地址计数并应答，其余全部交给 JDK 自带解析器）统计反向查询次数：

- 未改时：给了名字 `carplay-020000000002`，反向查询 1 次；名字恰好等于反向名时也是 1 次。2 项失败（`slice-w2/red-2.log`）。
- 没有给名字、名字为空两种情况：有反向查询，响应器名字是数字地址形式（`127-0-0-1.local.`）。改动前后都通过，说明这条路径没有被动到，也说明观察器确实看得到查询。
- 修改后 4 项通过：给了名字时查询 0 次，名字不变（`green-1.log`）。

第一次写这两个对照用例时预期写错了（以为没给名字时会用反向名），实际库在那种情况下最终用的是数字地址。改的是测试的预期，不是产品（`red.log` 是写错预期的那一次）。

独立审查（同一目录的 W2 报告）对这一提交没有提出 P1、P2 或 P3，并用自己的探针在两种 JVM 状态下得到同样的计数。它保留的限制这里一并记下：测试地址是回环地址，而产品拒绝回环地址，所以测试验证的是“传给库的地址对象和名字分支”，不是车上的地址和网络；解析器观察器对整个 shared 单测 JVM 生效，现在的测试是顺序执行的，将来如果在同一个 JVM 里并行执行需要另行隔离；第一版 RED 的结果 XML 没有保留；反向查询的同步调用不等于一定发出 DNS 报文，系统可能由 hosts 或缓存直接回答。

Android 4.3 上这次调用是否真的发生：按 AOSP 4.3_r3 源码，`InetAddress.getByName(数字文本)` 经 `parseNumericAddressNoThrow`、`disallowDeprecatedFormats` 到 `Libcore.os.inet_pton`；本地方法 `Posix_inet_pton` 调用 `sockaddrToInetAddress`，最后以空主机名调用 `getByAddress`；`getHostName()` 在主机名为空时调用 `getHostByAddrImpl`，即 `getnameinfo(NI_NAMEREQD)`。三个源文件由协调方提供，SHA-256 已在 M5 重新计算并与说明一致。这是标准平台的推断：OEM 的 libcore 可能不同，查询在车上要多久（取决于当时的 DNS 路径）没有数据。

### 回归

W1 最终版和 W2 之后：shared 的 `network`、`orchestration`、`transport` 三个包 60 个类 299 项，common 的 `CarPlayCloseGateTest`、`UncleanTeardownDeadEndReproTest`、`HostRevealReevaluationTest`、`WirelessDisconnectReportTest` 4 个类 29 项，零失败（`slice-w1/regress-v2.log`；W1 第一版时的同一组是 298 项，`slice-w2/regress-1.log`）。

### 结论的等级

| 说法 | 等级 |
|---|---|
| 库的 `close()` 固定约 3.0 秒，现在约 2.0 秒 | 主机实测；由库内的定时和等待决定，与无线电无关 |
| 每次无线拆除、重试、重连因此少等约 1 秒 | 由调用链推出；车上没有测 |
| 冷启动后的第一次连接因 W1 变快 | 不成立：那条路径上没有响应器要关 |
| goodbye 的内容和节奏与上游相同 | 源码与上游一致，测试断言节奏；线上报文没有观察 |
| 给了名字时不再做反向查询 | 主机实测（查询次数） |
| Android 4.3 上原来会做这次查询 | 读 AOSP 源码推断；本车没有验证 |
| 这次查询在车上占多少时间 | 未知 |
| 从点击到出画面快了多少 | 未测，不作声明 |
| `join` 不会重现上游当年的死锁 | 读代码的结论（调用方不持有相关的锁）；没有并发测试 |

### 没有改的

- 新建的响应器约 5 秒后才能应答自己的服务。它是否落在关键路径上取决于蓝牙、iAP2 和手机加入 Wi-Fi 各用多久，没有现场时间无法判断。
- 协调方提出的“启动 mDNS 阻塞蓝牙”：主机上创建和注册合计不到 10 毫秒，除 W2 的查询外没有发现固定等待。车上绑定服务、挂监听的耗时没有测。
- 热点已就绪时直接返回；已选手机时不做 profile 查询；iAP2 控制循环和发现是事件驱动的；Host 的重连退避是策略。这些都没有改。
- USB 的建链提速没有做。

### 需要父任务安排的现场读取（M5 不执行）

一段从点击连接（或开机自动连接）到出画面的带时间戳 logcat（`logcat -v threadtime`，标签 `xcertplay-usb`），最好再含一次断开后的自动重连。读已有的这些行之间的间隔：

`wireless bring-up generation=` → `wireless hotspot backend=` → `wireless AirPlay listener attached` → `wireless Bonjour services started` → `Bluetooth connect completed elapsedMs=` → `iap2 tx=0x5703` → `iap2 tx=0x4301` → `wireless bonjour: control probe attempts=` → 第一条 `airplay rx`；断开侧读 `teardown resource=Bonjour … elapsedMs=` 和 `teardown end elapsedMs=`。

目的：知道哪一段最长；`listener attached` 到 `Bonjour services started` 的间隔在 52 上含 W2 的那次查询，在 53 上不含；`teardown resource=Bonjour` 在 52 上应约 3 秒，在 53 上应约 2 秒。不需要改任何车机设置。

## 12 月 10 日（二）：C1 独立审查的两项 P2

审查报告在任务目录 `inputs/c1-review-20261210-e7fc1079f784`，没有 P1。

1. 原始 `control_packet` 行只有流类型，无法与 `feedback_timing` 行对应。`CarPlayAudioControlOriginTest`（真实 SETUP 入口和真实 UDP 端口）4 项在未改时全部失败（`output/slice-c1r/red.log`）：行里没有流标识、端口和来源。修改后每条原始行带 `audioStream=<n>`（进程内不重复的序号）、`audioType`、`streamConnectionID`、`localControlPort` 和 `from=<地址>:<端口>`，`feedback_timing` 行带同一个 `audioStream=<n>`。用例覆盖：同一条流两种行的键一致；同类型不同 audioType 的两条流各自署名；被替换的流和新流键不同；另一个来源端口发来的包照常读取并记录其来源。接收条件、播放、发给手机的内容没有变。回归：shared 的 `airplay`、`media`、`forensics` 三个包 67 个类 383 项，common 的 `DiagnosticRedactorTest` 10 项，零失败（`green-1.log`）。带来源地址的原始行仍然因为 `headHex=` 被排除在导出报告之外，`audioStream` 字段在报告的截断长度内。
2. `10-intent.md` 把软件估算写成了声学出声：已在此前的文档提交中改为“按软件估算……不是声学测量”，本轮又把第 6 点限定为“反馈里的采样位置已扣减，不是声学验证”。

复审（任务目录 `inputs/reviews-latest-20261210-bb0f1afc3692`）确认这两项 P2 已关闭，另给出一项不阻断的 P3：旧流的读线程如果在套接字被关闭之后才写日志，`localControlPort` 会读到 -1。已改为读线程启动时读一次端口号（主题 “diag: read the control port number once, while the socket is still bound”），相关三组测试 15 项通过（`output/slice-c1r/green-2-localport.log`）。

没有覆盖到的：“收到包之后、写日志之前套接字被关闭”这个时序没有做成确定性的测试，需要在读线程里加暂停点才能强制它。那条在途日志带的序号、音频类型、连接号是旧实例不可变的值，由“替换后键不同”的用例间接保证；端口号现在也是启动时取的固定值。序号是进程内递增的 32 位整数，只在本进程的诊断生命周期内不重复。

审查记录的既有限制没有改：`NtpClock` 的三个 volatile 不是同一次更新的原子快照，读单条 `phoneClockRttUs` 时要记得这一点。

## 12 月 10 日（二）：最终源码上的完整主机检查（M5）

在最后一个产品提交（主题 “diag: read the control port number once, while the socket is still bound”，其后只有文档提交）上重新完整执行（`--rerun-tasks`，日志和结果在 `output/final-20261210/`）。本轮中途每次改动产品或测试后都重跑过，较早的三次结果分别移到了同目录下的 `superseded-*` 子目录，数字以这一次为准：

- `:shared:testDebugUnitTest`：182 个类 1037 项，0 失败、0 错误、4 跳过。比 C1 那一次多 3 个类 12 项，就是本轮新增的三组测试（4、4、4 项）。W1 第一版时的同一检查是 1036 项。
- `:common:testDebugUnitTest`：94 个类 594 项，0 失败、0 错误、36 跳过。
- `:mobile:lintGeelyUsb`：0 错误、6 警告（与 52 相同）。
- 53 的 recipe 只核对了清单：`:mobile:processGeelyUsbManifest --init-script scripts/geely-wifilink-avdiag-53.init.gradle` 得到 versionCode 53、versionName `1.2.20-WIFILINK-AVDIAG`。没有组装 APK。

这些是主机结果。API 18 上的运行、DEX、签名和原生库的门禁由 Windows 构建时检查；本轮没有改动原生库、资源和签名相关文件。


## Windows53交付（2026-12-10）

固定M5最终源51cdea5（产品e93d72c）已由Windows构建验包：shared1037/common594零失败、47跳过，Lint0错误6警告。实际APK e1b45720199d，源码已推送开发分支、APK已上传OSS，匿名完整下载校验一致。产品独审无未关闭P1/P2，W1 watcher测试精度限制保留；C1仍仅诊断。完整身份、验证和待实车范围见[53发布记录](../../../RELEASE-53-20261210.md)。后续只改交付文档与recipe注释，执行体未变；53未装车，实车仍52。


## 12 月 10 日（三）：54，新建 mDNS 响应器的探测节奏（M5，主机取证）

起点 `892f2eb`。原件都在任务目录的 `output/slice-w3/`（下文只写文件名），完整回归在 `output/final-54-20261210/`。

### 修改前看到的

`CarPlayBonjour.start` 在蓝牙连接之前创建接口响应器并注册 AirPlay 服务，然后立即返回。响应器要先探测三次、再宣告两次，才会应答自己的名字（库里应答的门是"已宣告"）。

- 协议（RFC 6762 §8.1、§8.3，原文 `refs/rfc6762.txt`）：首次探测前随机等 0–250 ms，探测间隔 250 ms，最后一次探测后 250 ms 内仍须服从冲突，之后宣告至少两次、相隔至少 1 秒。
- 库（`Prober.start`，与官方 3.6.3 源码逐字相同，`refs/jmdns-upstream/`）：只有主机"已宣告"时才用上面的节奏，否则首次延迟和间隔都是 1 秒。刚创建的实例同样"未宣告"。
- 真实报文（`wire-baseline.log`，在本机真实 IPv4 组播出口上抓到）：探测 1030/2029/3034 ms，宣告 4038/5047 ms；每 100 ms 发一次的查询到 5068 ms 才第一次得到应答。关闭时 goodbye 在 6599/7603/8613 ms，三轮各隔约 1 秒。

### 第一版、独立审查的 P2、修正

第一版（未提交，补丁 `first-candidate-implementation.patch`，SHA-256 `fd432c1e…dce0a`，与审查固定的快照一致）给实例加"尚未争用"标志，在 `handleQuery`/`handleResponse` 末尾和 `__recover` 里置否。线上时间线 `wire-after.log`：探测 142/398/653 ms，宣告 1665/2674 ms。

独立审查（`inputs/review54-owner-p2-20261210`）给出反例：冲突分支先回退状态、放掉 owner，标志在 `ioLock`/`startResponder` 之后才写；其间另一线程注册服务启动的探测任务可以认领被放掉的主机并读到"尚未争用"。探针在第一版上得到 73/150/166 ms、周期 250，在 `892f2eb` 上恒为 1000/1000。结论成立，是本轮引入的，不是上游已有的。

修正：标志改在 `DNSStatefulObject.DefaultImplementation.revertState()` 里、回退状态并放掉 owner 之前写；库里只有四个冲突分支调用这个方法，冲突分支返回"有冲突"时必定已经调用过它。外层两处事后调用删除。`recover()` 的标记提前到 `cancelState()` 之前。标志只会由真变假。没有新线程、没有第二条快路径，`CarPlayController` 未动。

### 同一组入库测试在三份代码上的结果

`InterfaceMdnsStartupTest`（9 项）用库自己的构造入口创建真实响应器，套接字、定时器、状态机都是真的；`ObservedResponder` 只在库把报文交给套接字的那一刻记录时间，然后调用原方法。冲突和查询通过监听线程读到报文后调用的同一个入口送入，字节由测试自己拼，不经库的序列化。

| 代码 | 结果 | 原件 |
|---|---|---|
| `892f2eb` | 3 项失败：新实例探测 1009/2017/3019 ms、宣告 4029/5037 ms；查询 5110 ms 才得到应答；第 9 个探测任务也等了 1 秒 | `startup-red-baseline-892f2eb.log`、`xml-startup-red-baseline-892f2eb/` |
| 第一版 | 2 项失败，就是审查的交错：查询路径上注册后 244 ms 就探测改名后的主机；应答路径上 26 ms 就探测改名后的服务 | `startup-on-first-candidate.log`、`xml-startup-on-first-candidate/` |
| 修正后 | 9 项通过 | `startup-green.log`、`xml-startup-green/` |

修正后一次运行的数值：新实例主机探测 134/386/645 ms、宣告 1653/2657 ms，服务探测在注册后 86/342/599 ms、宣告 1610/2613 ms；真实 UDP 套接字在 2741 ms 收到对浏览查询的定向应答，且四次宣告全部发出之后才有应答；主机名被否认后 1010 ms 才重新探测，再隔 1002 ms；两条交错用例里改名后的主机和服务都在注册 1 秒后才探测；`recover()` 后 goodbye 三轮各隔约 1 秒，其后 1012 ms 探测，再隔 1011 ms；已宣告实例新加服务在注册后 157/408/665 ms 探测（上游原有的快分支，`892f2eb` 上同样通过）；5 秒内第 9 个探测任务按快节奏、第 10 个等 1 秒。

另外三项核对：

- 审查的探针 `OwnerRaceProbe.java`（SHA-256 `c30d2f5c…f9f`，未改）用修正后的类编译并连跑三次，都是 `delay=1000 period=1000`（`owner-race/fixed-owner-race.log`）。本机是 JDK 25 和 slf4j-api 1.7.36，审查用的是 JDK 17 和 1.7.30。
- 变异核对：临时让标记失效，冲突、两条交错、恢复共 4 项失败（`startup-mutation-no-mark.log`），随后按哈希恢复。
- 真实报文上的冲突（`wire-after-conflict.log`，第一版代码、单线程路径）：115 ms 送入否认应答后主机改名，重新探测在 1128/2131/3138 ms，宣告 4142 ms。

受影响回归（`affected-regression.log`）：shared 的 network、orchestration、transport 三个包 61 个类 308 项，common 的 `CarPlayCloseGateTest`、`UncleanTeardownDeadEndReproTest`、`HostRevealReevaluationTest`、`WirelessDisconnectReportTest` 共 29 项，0 失败，shared 跳过 1 项。

### 结论的等级

- 已由主机测试和本机真实报文证明：新建响应器从创建到第二次宣告由约 5.0 秒变为约 2.7 秒；最后一次探测到第一次宣告仍约 1 秒，两次宣告仍相隔约 1 秒；主机尚未宣告时冲突后、恢复后仍是 1 秒节奏，第 10 个探测任务起也是；goodbye 未变。
- 没有证明、不得写成结论：车上一次连接快了多少。响应器在蓝牙之前创建，这段等待可能和蓝牙、iAP2、手机入网重叠；重叠多少没有任何现场数据。不能写"冷启动省了 X 秒"。
- 探针里从临时端口发出的普通查询没有收到单播应答（`firstReplyMs=-1`）。这不是故障：监听线程只对带"请直接回复"位的问题按来源地址回复，其余一律组播回复，抓包端也确实看到了组播应答。入库的查询测试用的是带该位的问题和真实套接字。

### 主机测试会把报文发到开发机所在网络

回环上的抓包一直收不到库发出的报文，加入真实网卡后才收到，来源是本机局域网地址。原因是这台 macOS 上 Java 的双栈套接字不按设定的回环网卡发 IPv4 组播，而走默认组播路由。以 `-Djava.net.preferIPv4Stack=true` 重跑同一探针，报文全部留在回环上（`wire-explore-ipv4stack.log`）。

也就是说 53 的 `InterfaceMdnsShutdownTest`、`InterfaceMdnsHostNameLookupTest` 以及本轮的测试和探针，都在这台开发机的局域网上发出过少量 mDNS 报文；53 的关闭测试用的还是 `_airplay._tcp` 类型、名字 `shutdown-test`、地址 127.0.0.1，注释里却写着"不向真实网络发送"。本轮把服务类型换成 `_diplay-test._tcp`、更正了注释。没有为此改测试 JVM 的参数：那会影响两个模块的全部测试，Windows 上的行为也没有核对过。Windows 构建机上是否外发没有查。

### 没有改的

- `DNSConstants` 的所有间隔、`Announcer`、`Canceler`、应答门、53 的关闭等待。
- 热点就绪、服务挂接、蓝牙、iAP2、首帧路径、各超时和重试：没有现场时间线，不动。
- 上游已有的三处与协议不完全一致的行为，见 `vendor/jmdns/README.md` 同名一节。
- 音画：仍只有 53 的诊断。

### 需要父任务安排的现场读取（M5 不执行）

目的只有一个：判断这段等待在车上是否落在关键路径上。应用进程启动后的第一次无线连接，读 logcat 标签 `DiPlay-H52-mDNS`（进程内只记前 12 个收、发报文）。在 52 或 53 上，若手机的第一个查询（`RX … response=false`）早于第二次宣告（发出的第 7–10 个 `TX … response=true` 附近），而应答要等到宣告之后才出现，54 才可能缩短这一段；若手机的第一个查询本来就晚于 5 秒，54 对这次连接没有可见效果。同一段日志配上"蓝牙已连接""首帧"两个时刻即可算出重叠。

### 54 产品提交上的完整主机检查（M5）

在产品提交 `7303ddb`（主题 "wifi: let a new mDNS responder probe at the protocol's pace"，其后只有文档和 recipe）上完整执行（`--rerun-tasks`，日志、XML 和 Lint 报告在 `output/final-54-20261210/`）：

- `:shared:testDebugUnitTest`：183 个类 1046 项，0 失败、0 错误、4 跳过。比 53 多 1 个类 9 项，就是 `InterfaceMdnsStartupTest`。
- `:common:testDebugUnitTest`：94 个类 594 项，0 失败、0 错误、36 跳过。
- `:mobile:lintGeelyUsb`：0 错误、6 警告（与 52、53 相同）。
- 54 的 recipe 只核对了清单：`:mobile:processGeelyUsbManifest --init-script scripts/geely-wifistart-54.init.gradle` 得到 versionCode 54、versionName `1.2.21-WIFISTART`（`output/slice-w3/recipe54-manifest.log`）。没有组装 APK。

这些是主机结果，53 的结果不能外推到 54，54 的主机结果也不能外推到车上。Windows 构建时检查的是实际包对 API 18 的静态引用兼容性、DEX035、签名和受保护的资产与原生库；在 API 18 车机上的实际运行、连接耗时和音画只能由实车验收，构建不能代替；本轮改的是 `vendor/jmdns` 的三个 Java 文件，只用了已有的语言和库特性，没有改原生库、资源和签名相关文件。写下这一段时修正后的差异还没有经过新的独立审查；之后的复核和测试审查见下一节。

### 54 的独立审查收口：产品 P2 已关闭，本轮只修测试（M5）

原件在任务目录 `output/slice-w3t/`，最终完整回归在 `output/final-54b-20261210/`。

**产品**：独立复核（`inputs/M5-54-PROBER-OWNER-REVIEW-CLOSED-20261210.md`）在与 `7303ddb` 逐字节一致的三份源码上重跑同一反例，三次都是 1000/1000，并另行核对了新注册 250、主机回退后 1000、注册自带的 `recoverState` 不消耗首次资格、已宣告主机加新服务 250；原 P2 关闭，没有新的发现。本轮没有改产品行为，`Prober.java` 只改了注释。

**测试审查的三条意见**（`inputs/M5-54-STARTUP-TEST-REVIEW-20261210.md`）都成立，都已改：

1. 关闭用例在到达被测的 `close` 之前失败，会留下真实套接字、监听线程和非守护的状态定时器。现在该用例无论如何都关闭，然后再清记录。新增用例向同一个用例体注入提前失败，断言套接字已关闭、三个线程已结束。
2. 两条交错用例只在成功路径上放行并等待处理线程，线程里的异常也不会回到 JUnit。现在统一经过一个函数：无条件放行、等待、断言线程已结束、把它抛出的东西带回。新增两条用例分别在主线程和处理线程注入失败。
3. 缺少"最后一次探测之后、第一次宣告之前收到冲突"的回归。已新增。

把旧的生命周期写法临时放回去，三条生命周期用例全部失败（`lifecycle-red-old-shape.log`：套接字仍开着；处理线程仍在运行；线程里的异常没有带回）。恢复后 13 项全部通过（`startup-green-13.log`、`xml-startup-green-13/`）。

**观察窗用例的实测**（层级：冲突由测试拼字节、库解析后送入监听线程调用的 `handleResponse`，不经套接字接收；发送是真实的）：

| 库代码 | 三次探测 | 冲突送入 | 冲突后的探测 | 主机宣告 | 服务宣告（只记录） |
|---|---|---|---|---|---|
| `7303ddb` | 206/460/720 ms | 790 ms | 1800/2804/3811 ms | 4813/5822 ms | 1583/2590 ms |
| `892f2eb` | 1011/2018/3024 ms | 3088 ms | 4091/5098/6106 ms | 7110/8118 ms | 4035/5040 ms |

两份代码行为相同，只是冲突之前的节奏不同：原定在第三次探测后约 1 秒发出的主机宣告没有发出；冲突后约 1 秒开始重新探测，三次各隔约 1 秒；之后才有两次相隔约 1 秒的主机宣告。库在这个时刻把主机算作"宣告中"而不是"探测中"，因此不改名，用同一个名字重新探测。被否认的只是主机名，库不回退服务，服务仍按自己原来的时间宣告；这是上游行为，本轮只记录、不评判，也没有改。这条用例没有揭示新的产品问题。

同一份最终测试文件在 `892f2eb` 的库代码上：13 项中 3 项失败，仍是原来的三项（新实例首次探测 1008 ms、5051 ms 才应答、第 9 个探测任务等了 1 秒），见 `startup-13-on-baseline-892f2eb.log`。

**Windows 父任务的独立真实报文对照**（`inputs/WIRE-QUERY54-INDEPENDENT-COMPARISON.json`，不是 M5 做的）：同一台 Windows 主机、物理网卡上的真实组播查询，经真实监听线程解析，独立的临时端口 UDP 客户端按事务号和服务别名匹配应答。首次应答 `892f2eb` 三轮 5289/5125/5147 ms，`7303ddb` 三轮 2771/2824/2676 ms。单机双套接字，没有外部对端、没有抓包、没有车。它只证明这一阶段在主机上的差别，不是 CarPlay 冷启动的差别。M5 早先的临时探针里 `firstReplyMs=-1` 的负例保持原样，不被这组数据覆盖。

**措辞更正**：此前写的"冲突后、恢复后仍是 1 秒节奏"只对主机尚未宣告的实例成立；主机已宣告时走上游原有的快分支，不论此前是否有过冲突。`Prober.java` 的注释、`vendor/jmdns/README.md`、54 recipe 的注释和各文档已改成这个说法。"新实例约 5 秒后才应答"是主机上的观测值。

**最终完整主机检查**，在 `67926c0` 上（`--rerun-tasks`）：

- `:shared:testDebugUnitTest`：183 个类 1050 项，0 失败、0 错误、4 跳过（`NativeChaChaHostTest`、`AirPlayPortSelectorTest`，与此前相同）。
- `:common:testDebugUnitTest`：94 个类 594 项，0 失败、0 错误、36 跳过（与此前相同）。跳过合计 40 项，没有变化。
- `:mobile:lintGeelyUsb`：0 错误、6 警告。
- 受影响回归（`affected-regression.log`）：shared 三个包 61 个类 312 项，common 四个类 29 项，0 失败，shared 跳过 1 项。

`7303ddb` 上那次完整检查（shared 1046 项）是中间结果，以这一次为准。测试修订（`73c8649`）和措辞修订（`67926c0`）还没有经过新的独立审查。相对 `7303ddb`，产品源码只有 `Prober.java` 的注释不同，Windows 的真实报文对照仍对应同一行为。

文档独立审查（`inputs/M5-54-FINAL-DOCS-REVIEW-20261210.md`，针对 `be1558e`）没有 P1/P2，两条 P3 都成立：“冲突后一律 1 秒”的说法过宽（已在 `67926c0` 和随后的文档提交里限定为主机未宣告时）；上一节曾把“API 18 上的运行”写成 Windows 构建会检查，这是错的，已改成上面的说法。53 那一节里的同类旧句是当时的记录，没有改，也不外推到 54。

Windows 父任务已在 `67926c0` 上开始构建和验包；从该提交起产品源码、测试和 recipe 不再改动，其后只有文档提交。各头的含义：功能 `7303ddb`，测试 `73c8649`，构建源 `67926c0`，文档头以任务目录的 `NATIVE-WIFISTART-54-RESULT.json` 为准。


## Windows54交付（2026-12-10）

固定源67926c0（产品7303ddb，测试73c8649）由Windows构建验包：1050+594项零失败、47跳过，startup13项0跳过，Lint0错误6警告；M5最终同1644项/40跳过。产品、正式测试和实际APK独审均完成。APK0368f045616d已上传OSS并匿名完整下载核SHA，源码已推送开发分支；M5文档头820cc4f及之后交付说明未改产品、测试或recipe。真实单机SocketListener QU对照约5.2秒→2.8秒不外推车上省时。现车仍52，54未装车，音画问题未修复。此前M5阶段的“未构建/未推送/待独审”保留其当时状态，以本节当前交付为准。身份和验证范围见[54发布记录](../../../RELEASE-54-20261210.md)。

## 12 月 11 日：55，连接计时与 ANW 状态轮询（M5，主机取证）

基线 M5 HEAD `820cc4f`，工作区干净。全部是主机上的结果；没有连接、安装或读取车机。

### 现场唯一的一行说明了什么

`18:23:16.530 CONNECTION_DIAGNOSTIC attempt=2 run=1 phase=WIRELESS controllerAgeMs=6049 stage=CarPlayStatus$WirelessActive previousStageObservedMs=3640`（54，pid 7733）。按代码读：第 2 个控制器创建后 6049 毫秒，主线程观察到 `WirelessActive`，距上一次状态观察 3640 毫秒。`WirelessActive` 是 iAP2 隧道就绪、蓝牙引导通道已释放。它不含用户点击到控制器创建这一段，不含首帧，也不含首页让出画面；两个数都在主线程取，带界面排队时间。所以它不是“点了之后多久出画面”，也推不出这个数。

### 本车走哪个蓝牙后端

`CarPlayController` 里只有 `geelyBluetoothEnabled` 为真才创建 `AnwBluetoothBackend`；该值读自 `geely_h52_bluetooth_connection_enabled`，默认 `false`，只有设置页开关写它。`wireless-rfcomm` 在代码里是 `Iap2Session.openWireless` 的 `traceContext`，只在未启用 ANW 时使用（启用时是 `wireless-h52-anw`）；另一处 `wireless-rfcomm-connect` 是线程名，不进应用日志。因此旧日志里的 `wireless-rfcomm` 与“本车走标准 RFCOMM”一致。手上没有同一次连接直接写出 `wireless Bluetooth backend=` 的那一行，所以仍不作定论；55 的计时行在 `bt_begin`、`bt_connected` 和结尾都带 `backend=Android` 或 `backend=H52-ANW`，装车后第一次连接即可确认。

### ANW 轮询多等了多少（先量、后改）

原逻辑：请求被接受后立刻查一次链路状态，没连上就睡 1000 毫秒再查，最多 15 秒。厂商回调（`IAnwSPPDataCallBack`）只有收数据一个事务，没有“已连接”通知，所以发现链路只能靠查询。取消在每次循环开头检查；单次 Binder 调用 3 秒超时；超时或取消后释放自己的槽位。这些都没有动。

入库测试 `AnwBluetoothBackendTest` 用进程内的替身服务（回复没有延迟）让链路在请求后 T 毫秒建好，量 `connect()` 何时返回、查了几次。`EVERY_SECOND` 就是原逻辑，逐字未改。

| 链路建好（请求后） | 原逻辑返回 / 查询次数 | 新逻辑返回 / 查询次数 |
|---|---|---|
| 100 ms | 1006 ms / 2 | 251 ms / 2 |
| 700 ms | 1010 ms / 2 | 763 ms / 4 |
| 1300 ms | 2015 ms / 3 | 1527 ms / 7 |
| 2600 ms | 3025 ms / 4 | 3052 ms / 10 |

表里是最终完整主机检查那一次的数；此前单独运行时为 1010/261、1010/771、2017/1544、3027/3062，两次相差在 20 毫秒以内。

假设 H2 成立：多等的是查询间隔。改法是请求后头 2 秒每 250 毫秒查一次，之后回到 1 秒；每次连接最多多查 6 次，是一个固定上限，不随等待时间增长；每次都是收到上一次回复之后才开始睡，慢的服务不会被并发查询。链路在 2 秒之后才建好时两种节奏一样。

这是主机估算：替身服务没有真实的 Binder 延迟和 RFCOMM 建链时间，表里的数只说明间隔本身的代价。ANW 默认关闭，本车很可能走标准后端，那样这一项对本车一次连接没有任何影响。不得写成本车快了多少。真实厂商服务在 250 毫秒间隔下的表现没有验证过；对照文件 `anw-connect-poll-1s.enabled`（放在应用私有 `files/` 或外部 `files/` 目录）恢复原来的 1 秒间隔，用同一个包比较，每次连接读一次。

### 计时记录

`CONNECTION_TIMING` 行写进私有会话日志 `files/logs/diplay.log`（512 KiB，连同 `previous.log`、`previous-2.log` … `previous-7.log` 共约 4 MiB，原有上限未变，没有新增存储），同时进 logcat（标签 `DiPlayTiming`）和取证的连接事件。每次连接一个 `attempt` 编号（进程内递增），`gen` 是宿主的 `restartGeneration`：这条记录所属的控制器的代次（重启时是新控制器的代次，不是被拆掉那个的）。

- 每个事件一行：`CONNECTION_TIMING attempt=7 gen=3 event=bt_connected tMs=1858 backend=Android`。`tMs` 是距这次请求的毫秒数，单调时钟。
- 结尾三类行：`summary=end`（`outcome`、`totalMs`、`trigger`、`transport`、`backend`、`firstFrameMs`、`textureMs`、`revealMs`，失败时有 `failureClass`）；`summary=marks`（全部事件及时刻，过长分 `part=1of2`）；`summary=spans`（阶段耗时）。
- `outcome`：`displayed`、`failed`、`cancelled`、`restarted`（拆掉重连，下一次的 `parent` 指回它）、`superseded`（还没有控制器就被新的请求取代）、`closed`、`shutdown`。
- `trigger`：`user`、`auto_start`、`launch_intent`、`user_retry`、`retry_after_loss`、`display_change`、`internal_retry`、`unspecified`。

事件及其位置：

| 事件 | 取自 |
|---|---|
| `request` | 宿主收到请求（点“打开连接”、开机自动连接、意图启动、点重试、断开后重连开始拆旧连接时） |
| `ctl_created`、`ctl_started` | 控制器构造完成、`start()` |
| `mfi_ready`、`hotspot_begin`、`hotspot_ready`、`network_attach` | 控制器报告对应状态的线程上 |
| `listener_ready` | AirPlay TCP 监听已绑定 |
| `bonjour_begin`、`bonjour_started` | 创建响应器之前、`start()` 返回之后。响应器的探测和宣告在后台继续，这一段不代表手机已能发现 |
| `bt_begin`、`bt_connected` | 蓝牙连接调用前后，两种后端同一位置 |
| `iap2_link`、`iap2_identified`、`iap2_authenticated`、`wifi_config_sent`、`start_session_sent` | iAP2 链路打开、识别、认证、发出 Wi-Fi 配置、发出启动会话 |
| `airplay_first_request` | AirPlay 控制连接上解析出的第一个请求 |
| `airplay_record`、`iap2_tunnel_ready`、`handoff_done` | RECORD、隧道 iAP2 就绪、`WirelessActive`。都不是画面 |
| `main_stream_begin` | 主画面流建立；记到建立它的那一轮的记录上 |
| `main_first_frame` | 该主画面流第一张解码画面交给 surface（解码线程）；按流的 epoch 找记录 |
| `texture_first_update` | sink 当前的主画面流已有画面时，TextureView 的第一次更新；记到这条流所属的记录上 |
| `revealed` | 两个首页面板已设为不可见之后（界面线程，视图状态；没有它们的那一帧稍后才画，量不到） |
| USB：`usb_discover`、`usb_data_paths`、`lockdown_pair`、`carkit_connect`、`iap2_control` | 对应状态 |

读法上的限制：

- 屏幕实际亮出这一帧的时刻软件量不到。`texture_first_update`（视图取到一帧）和 `revealed`（首页面板的可见性已改）是最接近的两个软件代理，都不是画出来的像素；`displayed` 只表示这两个都出现了，`totalMs` 取后到的那个。
- `totalMs` 从请求算起，包含权限弹窗、选择手机之后的等待等宿主侧时间；断开后重连的起点是开始拆旧连接的时刻，不含之前的退避等待。
- 阶段耗时是两个事件之差，彼此重叠也有空档（响应器在蓝牙连接期间宣告，手机入网期间 iAP2 还在继续），行内带 `overlap=1`，不能相加，也不等于 `totalMs`。
- 同一事件只记第一次；重复次数在结尾的 `duplicates`。记录结束后到达的事件一律丢弃，旧属主的迟到回调写不进自己的记录，也到不了下一次连接。画面类事件按主画面流的 epoch 归属：控制器内部重试之后，旧流还在显示的画面、旧解码器的迟到输出、已被取代那一轮的会话晚建的流，都不记到新记录上。
- 已经显示过的连接之后再断开，不改写那次记录；重连是新的一次。用户停在首页不让画面揭示时，记录不会以 `displayed` 结束，事件行仍然逐条在。
- Activity 销毁时，队列里已经为它的日志排好的行照常写完，之后写线程才关闭那个日志句柄；销毁线程不等待。只有队列溢出（256 条）时最旧的行才会被丢掉，`droppedCount` 有计数。

### 持久化与脱敏

`DiagnosticRedactor` 原来按关键词整行丢弃（`certificate`、`token`、`pass…`、`ssid` 等）。结尾行带失败类名，类名里含这些词（例如 `CertificateException`）会让整条结尾行消失。现在对计时行按固定字段名和受限字符集（字母、数字、`_ $ + , -`）整行放行；值里不能有 `:`、`.`、`=`、空格，放不进地址、MAC 或自由文本，长十六进制串照旧替换。不符合这个格式的行仍走原规则。计时行不含手机名、MAC、SSID、密码、地址和协议字节。

写入用单独的有界队列（256 条，不与 AAC 诊断共用），调用线程只入队。主线程和解码线程不做文件读写。

### 测试

（本小节和下一小节是审查前那一版的记录，保留原样；修订后的测试、数量和完整检查见文末“独立审查后的修订：复现与验证”。）

- `ConnectionTimelineTest`（11 项）：总时长从请求算起且 RECORD、`WirelessActive`、首帧都不结束记录；并行阶段各自报告、不相加；重复首帧只记第一次、只写一行；取消、失败、重启各有结尾且先到的结尾为准；旧属主的迟到回调写不进自己的记录也到不了下一次；已显示的记录不被之后的断开改写；控制器内部重启生成带 `parent` 的新记录，属主已放弃时不生成；每行不超过 400 字符且只有标签和数字；16 线程同报一个事件只记一次；写入失败不影响调用方；状态映射。
- `ConnectionTimingLogTest`（4 项，Robolectric）：整次连接写入真实 `SessionLogFile` 后逐行读回，与发出的完全一致（含 `failureClass=CertificateException`）；文件轮转被卡住时调用方照常返回，放开后一行不少；旧 Activity 只释放自己的日志；白名单只对固定字段生效。
- `HostConnectionTimingTest`（3 项，Robolectric）：宿主的请求在会话日志里开出记录，新的请求把旧的记为 `superseded`；没有控制器时回到首页记为 `cancelled`；真实 `createMediaSink` 的首帧回调只写一次，记录结束后不再写，也到不了下一次。
- `AnwBluetoothBackendTest` 新增 3 项：上表的测量；2 秒之后两种节奏相同且多查不超过 6 次；早期查询期间取消仍释放槽位。原有 7 项未改断言。
- `CarPlayConnectionDiagnosticLogTest` 一处反射调用随 `createMediaSink` 多一个参数而更新。

### 完整主机检查（M5，工作区改动，未提交）

`:shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb`，JDK 25，`-PgeelyPerformanceStage=B -PgeelyWifiQuiet=false`，离线：shared 1064 / common 601 零失败、零错误，跳过 4 / 36（与 54 相同）；Lint 0 错误 6 警告（与 54 相同的 6 条）。shared 比 54 的 1050 多 14 项（`ConnectionTimelineTest` 11、`AnwBluetoothBackendTest` 新增 3），common 比 594 多 7 项（`ConnectionTimingLogTest` 4、`HostConnectionTimingTest` 3）。

第一次完整运行有 3 个既有测试失败，原因都是它们按原签名反射调用宿主或控制器的私有方法（`createMediaSink`、`startConnection`、`wirelessSessionListener`），而当时的改动改了这些签名。处理：`startConnection(Boolean)`、`restartCarPlay(String)`、`wirelessSessionListener(Int)` 恢复原签名（触发类型走重载，监听器在创建时取当前记录）；`createMediaSink` 确实多一个参数，更新了 `CarPlayConnectionDiagnosticLogTest` 里的那一处调用。没有放宽任何断言。

mDNS 真网络测试（`InterfaceMdns*`）随完整套件照常运行，仍只用测试名字和 `_diplay-test` 类型；本轮没有改它们，也没有改 `vendor/jmdns`。

### 独立审查后的修订：复现与验证（M5，主机，2026-12-11 同日）

审查快照的短哈希为宿主 `07700572`、`ConnectionTimingLog` `e6325b61`、控制器 `8f0b4677`、`ConnectionTimeline` `63f32b56`；本轮开始时工作区里宿主是 `90ff41f7`、控制器是 `30c30f4f`，另两个相同。四项问题都在实际文件上核实成立。

**P2-1 的调用链**：`restartWireless()` 把控制器的 `timing` 换成后继记录，媒体引擎和 sink 不换。宿主 `createMediaSink` 的两个闭包捕获的是创建时的记录，重试后新流的开始和首帧投给已结束的旧记录、被丢弃。`onSurfaceTextureUpdated` 和 `updateDebugOverlays` 读的是 `controller.connectionAttempt`，而旧流在它的会话关闭之前仍是 sink 的当前流、仍有画面，所以后继记录一产生就被记上 `texture_first_update` 和 `revealed`。

复现（改之前）：`HostInternalRetryTimingTest` 用真实的宿主 Activity、宿主自己创建的 sink、真实控制器的 `restartWireless()`。在未改的代码上，断言“旧流的画面不得结束重试的记录”失败：后继记录在重试后立刻以 `displayed` 结束，没有自己的流开始和首帧。比审查描述的还多一层：不只是缺首帧耗时，而是总时长本身是假的。

改后同一测试通过，并覆盖：旧流仍在显示时新记录不动；旧流结束、新流建立后，旧解码器的迟到回调不记；新流的开始、首帧、揭示、TextureView 更新各一行，结尾带 `firstFrameMs`、`textureMs`、`revealMs` 和 `parent`；已结束的旧记录没有新增行。第二项测试：已被取代的一轮的会话晚建一条流并出画面，sink 确实显示了它，但新旧两条记录都不记；随后新一轮自己的流完整记下。

**P2-2**：`ConnectionTimingLogTest` 把写线程卡在另一个日志的轮转里（闩锁，不靠睡眠决定先后），此时为旧日志排入一整次连接（请求、全部事件、结尾），接上新日志，销毁旧 Activity 的日志，再放行。改之前旧日志里一行都没有（断言失败，期望的是完整记录）；改之后旧日志里是完整且顺序一致的整条记录，新日志里只有之后的行、没有旧记录的任何一行，销毁调用不等待，旧句柄在写完后关闭（之后的写入被拒）。另有溢出一项：关闭项被 300 条新行挤掉后，旧句柄仍被关闭。宿主层一项：真实 `onDestroy`，写线程被卡住，放行后记录完整、句柄已关；把宿主临时改回“直接关闭”时这一项失败，确认它有效，随后恢复。原来那项先 `awaitIdle` 再关闭的测试确实没有覆盖到竞态，已被上面第一项取代。

**口径 3**：`HostConnectionTimingTest` 调真实的 `restartCarPlay`（拆除线程挂起，不启动任何东西）。改之前新记录是 `gen=4`、宿主代次已是 5（断言失败）；改之后新记录 `gen=5`，旧记录以 `gen=4 … outcome=restarted` 结束。

**口径 4**：同一集成测试在每条 `revealed` 行写出的那一刻读首页面板的可见性。改之前两次都是“仍显示”，改之后两次都是“已隐藏”。

**ANW 对照开关的接线**（补上此前没有测试的一段）：`HostConnectionTimingTest` 证明对照文件 `anw-connect-poll-1s.enabled` 只在启用厂商后端时让 `anwLegacyConnectPolling` 为真，默认和标准后端下都为假。控制器把这个值换成轮询节奏的那一行在 `runWireless` 里，主机上跑不到，只读过代码。

**ANW 前后测量，本轮完整检查的数**（同一入库测试，替身服务，不是车上数据）：

| 链路建好（请求后） | 原节奏返回 / 查询次数 | 新节奏返回 / 查询次数 |
|---|---|---|
| 100 ms | 1009 ms / 2 | 255 ms / 2 |
| 700 ms | 1005 ms / 2 | 774 ms / 4 |
| 1300 ms | 2014 ms / 3 | 1553 ms / 7 |
| 2600 ms | 3023 ms / 4 | 3067 ms / 10 |

与上文两次相差在 30 毫秒以内，查询次数相同。

**连接计时的“优化前后”**：没有，也做不出来。计时本身不改变连接快慢；一次完整连接从请求到出画面的真实时长只有车上的日志能给出，主机上只验证了记录的归属、完整性和落盘。

**测试数量**：`ConnectionTimelineTest` 14 项（新增 3 项 `MainStreamTiming`：按 epoch 归属、被取代的一轮和无属主的流、另一线程在建立期间报告的流）；`ConnectionTimingLogTest` 5 项（1 项被取代、新增 2 项）；`HostConnectionTimingTest` 4 项（原“sink 闭包”一项随该闭包删除而去掉，新增代次和 ANW 接线两项）；`HostInternalRetryTimingTest` 3 项（新增）。`CarPlayConnectionDiagnosticLogTest` 恢复到与 `820cc4f` 相同。

**完整主机检查（修订后的工作区，未提交）**：同一命令，shared 1067 / common 606 零失败、零错误，跳过 4 / 36；Lint 0 错误 6 警告（同样的 6 条）。此前一次完整运行有 3 项失败：两项是本轮新写的测试自身写错（一处断言把“旧记录丢弃了一次迟到事件”写成了 0，一处夹具没有初始化 `airPlayIdentity`），改的是测试；一项是既有的 `CarPlayAudioControlOriginTest.rawControlLineAndFeedbackLineNameTheSameStream`（53 加入，走回环 UDP、3 秒期限），本轮没有碰它涉及的代码，单独重跑 4 次和随后的完整运行都通过，按负载下的偶发记录，没有改它。

**仍然只是主机模拟、车上未知的**：见 `20-checkpoint.md` 同名小节。


### 2026-12-12 56 / PARALLEL

55 显示前替换主流可能混用首帧和纹理时间，实际发送次序也可能与累进阶段不同。56 用实际成功发送事件计时，主流替换时重置画面时间，等待三个画面事件。日志同路径双句柄测试在 55 丢行，56 串行后通过。ANW 查询耗时 32ms、210ms 的两种模拟分别在 2096ms 和 14730ms 确认；额外查询单次慢 900ms 的反例由超时变为 14975ms 确认。预读不使用隧道线程，等待上限 25ms。均为开发机测试，不能据此推算实车提速。新的 config_to_request 替代 55 的 wifi_join，阶段边界与交付数据见 docs/RELEASE-56-20261212.md。

## 2026-12-12 57 / WAKE

在 Windows 上以 56 的 `682ac9c` 为基线。第一次全量回归期间补充了新测试，第二次全量回归期间继续修复审查问题。这两次即使 Gradle 成功，均因源码摘要变化排除在交付凭据之外。采用最后一次固定源码的全量结果。

### 回归证据

- 56 的两个异常顺序分别是 A 激活、B 激活、A 结束，以及 A 结束后 B 在重试期限内激活。旧实现会在 2 秒后要求拆除。Host 回归在 1999 和 2001 毫秒核对重建次数，覆盖真实断开、恢复、重复通知及不可由新会话修复的传输故障。
- 首次审查后补测真实媒体入口。修复前先出画后 RECORD 会在 60 秒后被判为停滞。B 接管后 A 再次 SETUP 仍能拿到屏幕端口。新测试同时覆盖旧音频、type-130 延迟附接、重复 RECORD 和替换主屏。
- 进一步重放了三种顺序。B 的隧道在 A 活跃时就绪，随后才收到 B 的 RECORD。主屏出画后 62 秒仍未收到 RECORD。故障上报后、界面处理前隧道已替换。旧代码分别丢失就绪信号、误报停滞、显示重试。修复后用 Host、控制器、启动超时、连接确认四组共 40 项定向测试复核，均通过。
- Bonjour 工作线程回归使用回环 HTTP，覆盖地址变更、移除、重试、旧请求不返回和退出。认证回归覆盖一次交接、材料变化后完整校验和错误材料拒绝。无线控制回归覆盖末片入队与写完时间戳一致、写失败、部分分片、ACK、重传、背压、关闭和空闲唤醒。
- 独立规格和质量复核均完成。以上都是主机环境，未连接车机。

### 握手等待和空闲开销

在同一 Windows JVM 环境分别加载基线及候选的链路实现，通过 CallbackDuplexByteStream 完成模拟协商并收到控制请求。发送前先等待指定时间，然后测量 sendControl 返回到写回调入口。每组 4 次，下表为中位数，单位毫秒。

| 答复前等待 | 56 | 57 |
| ---: | ---: | ---: |
| 0 | 100.175 | 0.049 |
| 10 | 89.979 | 0.091 |
| 50 | 50.373 | 0.081 |

另测 3 个 5 秒空闲窗口。ThreadMXBean 记录链路线程进入等待次数分别为 56 的 51、55、51 和 57 的 51、54、51，采样时线程均为 TIMED_WAITING。线程 CPU 时间差均显示为 0 毫秒，受分辨率限制，不能据此声称零消耗。新命令唤醒没有带来持续 5 毫秒轮询。两组测量都不含车机、蓝牙射频或 iPhone。没有测量整车冷启动或断开恢复耗时。

最终同一份源码在 Windows 上执行 shared 和 common 的完整单元测试及 geelyUsb Lint。shared 1112 项，跳过 6 项。common 636 项，跳过 41 项。合计 1701 项通过，47 项跳过，失败和错误均为 0。按类名与用例名逐项对照 56，新增 56 项，无移除或新增跳过。Lint 0 错误，6 条既有警告的编号和内容均未变。测试前后的源码和版本脚本摘要一致。
