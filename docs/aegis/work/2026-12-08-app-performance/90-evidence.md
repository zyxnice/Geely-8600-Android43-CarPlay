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
