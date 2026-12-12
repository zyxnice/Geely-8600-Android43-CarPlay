# 12 月 10 日：Wi-Fi 连接速度优先，音画同步保留（当前状态以本节为准）

52 已装车。连接、画面、声音、触控和 60 秒地图拖动得到用户确认；音画同步没有通过：iPhone 屏幕上看抖音，声音从车内喇叭出，仍明显晚。只测了抖音，没有物理测量。

同一天用户把顺序改为先做 Wi-Fi 连接速度，音画同步随后继续。需求和假设在 `10-intent.md` 文末 12 月 10 日两节，证据在 `90-evidence.md` 文末 12 月 10 日两节。

| 项目 | 状态 |
|---|---|
| W1：无线拆除在 mDNS 的 goodbye 之后白等 1 秒 | 已提交，分两次：第一次（主题 “wifi: stop the mDNS responder holding every wireless teardown for three seconds”）同时把 goodbye 间隔缩到 250 毫秒；协调方指出这与 RFC 6762 第 6 节冲突，第二次（主题 “wifi: keep the goodbye pacing; remove only the dead second after it”）恢复了 1 秒节奏，只去掉其后的 1 秒空等。最终状态：先 RED（3 项，goodbye 结束后 1004–1010 毫秒才返回）后 GREEN；主机上 `close()` 从约 3.0 秒到约 2.0 秒。只作用于拆除、重试、重连，不作用于冷启动后的第一次连接 |
| W2：建链时一次无用的反向 DNS 查询 | 已提交（主题 “wifi: drop a reverse DNS lookup from the wireless bring-up that could not change anything”）。先 RED（2 项，查询 1 次）后 GREEN（0 次）；没有给名字的路径保持原样并有测试 |
| 车上的连接秒数 | 没有测。没有任何现场日志覆盖无线连接的开始。上面两项不能写成“快了几秒” |
| USB 建链提速 | 没有做 |
| C1（音频控制端口观测） | 已提交。独立审查的两项 P2 已处理并经复审关闭：原始行补上流标识、本地端口和来源（主题 “diag: say which stream read a control packet, on which port and from whom”）；软件估算与声学出声的措辞已更正 |
| 音画同步的根因和修复 | 没有定位，没有修。方向取决于 C1 在车上读到的数值，见 90-evidence 的读法表 |
| 53 身份 | 53 / `1.2.20-WIFILINK-AVDIAG`，recipe `scripts/geely-wifilink-avdiag-53.init.gradle`（原暂定名 AVTIMELINE 已改）。52 的 recipe 和包不动。是否构建由 Windows 决定 |

最终源码上的完整主机检查（M5）：shared 182 个类 1037 项、common 94 个类 594 项，均 0 失败；Lint 0 错误 6 警告。原件在任务 `output/final-20261210/`。

没有推送、没有上传、没有构建 APK、没有连接或操作车机。

下一步需要的最少现场证据：

1. Wi-Fi：一段从点击连接（或开机自动连接）到出画面的带时间戳 logcat，标签 `xcertplay-usb`。读这些已有的行之间的间隔：`wireless bring-up generation=`、`wireless hotspot backend=`、`wireless AirPlay listener attached`、`wireless Bonjour services started`、`Bluetooth connect completed elapsedMs=`、`iap2 tx=0x5703`/`0x4301`、`wireless bonjour: control probe attempts=`、第一条 `airplay rx`；断开或重试时读 `teardown resource=… elapsedMs=` 和 `teardown end elapsedMs=`。有了它才能知道哪一段最长、W1/W2 在车上值多少。
2. 音画同步：用户对比 iPhone 自带播放器（照片或 Safari）与抖音，不需要新包。
3. 音画同步：装 53 后，抖音播放时只读采集一段包含音乐流开头的 logcat，读 `control_packet` 行和 `feedback_timing` 行的新字段。
4. 一段覆盖连接开始的 logcat 同时能给出 `/info` 的实际响应（与第 1 条可以是同一段）。

仍需实车确认的：W1/W2 之后的实际连接和重连时间；W2 的那次查询在本车是否真的发生、占多久；控制端口上是否有时间宣告及其格式；任何音画同步修复的实际效果。

独立审查的状态：W1 的第一次提交已审，结论是一项 P2（goodbye 间隔必须恢复 1 秒），第二次提交已按此修正，测试也按审查要求拆成“逐轮节奏”和“尾部等待”两部分（主题 “test: check each goodbye round's spacing, not just the total”）；修正后的提交正在复审，结论还没有收到，其中用 `join` 代替审查建议的 20 毫秒轮询这一点需要复审确认；在此之前不能说全部审查通过。W2 已审，没有 P1/P2/P3。C1 的两项 P2 经复审关闭，复审给出的一项不阻断的 P3（关闭后的在途日志端口号读到 -1）已改（主题 “diag: read the control port number once, while the socket is still bound”），这个小改动本身还没有复审。

# 52 续接（2026-12-09，原生 Mac Fable；52 候选的记录）

分支 `codex/native-repair-av-perf-20261209`，起点 `43819d1`。只在本地提交，未 push、未构建分发 APK、未联系车机或云。需求、逐项处置和计划在 `10-intent.md` 文末“52 续接”，证据在 `90-evidence.md` 文末同名各节。下方所有 51 段落是各自提交时的历史记录。

| 切片 | 状态 | 内容 |
|---|---|---|
| A1 | 已提交（见 `git log`，主题 “fix: wait for known storage…”） | P1-1：取证 runtime 等预算输入已知后才开始磁盘侧工作；平台根别名；未挂载不当 0；说明性字段不再中断初始化或事件包提交。真实 `setUp` 接线测试 7 项先 RED 后 GREEN。 |
| A1b | 已提交（主题 “fix: treat an unanswerable app external directory…”） | A1 独立审查的条件性 P1：已挂载但 `getExternalFilesDir` 返回 null 或抛错时不再按“无外部历史”启动，改为具名未知并等待。真实接线测试先 RED 后 GREEN。 |
| A1c | 已提交（主题 “fix: promise the frame trace its bound in both directories…”） | 复审 P1-FALLBACK：帧日志可写的两个目录都预留 64MiB 上界，同目录去重，关闭时只计实际。真实 producer 工厂、真实 Store 准入、真实帧日志写入者，先 RED 后 GREEN。 |
| A1d | 已提交（主题 “fix: keep a linked frame-trace directory…”） | A1c 复审的新 P2：帧日志候选目录自身是符号链接时不再被 canonical 去重合并，仍由严格扫描拒绝；正常的同目录去重不变。真实 producer 工厂与真实 Store 上先 RED 后 GREEN。复审 P3（用例断言消息有副作用、证据里“初始化时拒绝”的说法有误）已另行更正，产品未改。 |
| A2 | 已提交（主题 “fix: tell the user why a report was not saved…”） | P2-1：属主给出失败类别，Host 与设置页两个入口显示原因和下一步，六语言；原异常进日志。真实 Activity 与真实 `saveLegacy` 测试先 RED 后 GREEN。Gate 2 渲染验收待做。 |
| A2b | 已提交（主题 “fix: name unreadable free space, plain busy…”） | A2 独立审查三项 P2：读不到空间归为存储未就绪；“繁忙”不再声称在记录故障（六语言）；原异常在页面生命周期判断之前记录。两个入口与属主先 RED 后 GREEN。 |
| A3 | 已提交（主题 “perf: sample the budget status on demand…”） | P2-2：先测量（空闲 11.5 秒 4 遍 producer 扫描、2 次根扫描；生产中无读者），再把状态采样改为按需；准入的新鲜扫描不变。 |
| A5 | 已提交（主题 “fix: close an audio capture without waiting for a budget scan…”） | P3-2：媒体线程关闭 capture 不再等准入或 Store 扫描，预留由磁盘 worker 归还，归还前照常计费。P3-3：flush 失败后仍关闭文件，未确认的关闭照旧保留债务与当前代。真实 `media.onAudio`、真实 UDP 包与真实 runtime 上先 RED 后 GREEN。 |
| A5b | 已提交（主题 “fix: return the promises of closed captures before the last facts…”） | A5 独立审查 P2：停止落在下一轮 tick 之前时，先归还已确认关闭的采集预留，再处理最后的故障；未关闭或未确认的写入者不提前归还。真实 runtime、Store 和正常关闭的 capture 上先 RED（连续 4 次）后 GREEN。 |
| A4 / A6 | 已提交（主题 “fix: redraw a Host that was rebuilt…”） | P3-1：普通断开期间重建的 Host 在断开干净完成后重绘（请求的断开回到空闲首页），真实 Activity 全生命周期上先 RED 后 GREEN；门的释放规则未改。P3-4：保留为设计限制并用一个刻画用例固定，理由见 10-intent。 |
| B1 | 已提交（主题 “fix: tell the phone which audio sample is audible…”） | 无线 AAC 音乐流回答手机的播放位置由“混音器取走的位置”改为“已出声的位置”（减去平台自报的轨道以下输出延迟，读不到或不可信时为 0，与 51 相同）；带诊断字段和车上对照开关。主机上证明了映射与接线，车上的实际效果未验证。 |
| B1b | 已提交（主题 “fix: let the tail play out after the head stops…”） | B1 独立审查两项 P2：缓冲耗尽后报告的位置在一个输出延迟内到达已播放的末端并保持，恢复后不再重走旧尾段；总延迟与轨道容量每次成对重读，内部重建后变大的缓冲不再被算成输出通路。未改动的渲染器上先 RED（3 项）后 GREEN。 |
| B2 | 已提交（主题 “perf: show the decoded picture just before the newest…”） | 主屏解码输出：同一轮取出两张时，在估计显示队列为空的前提下把紧挨着最新的前一张也提交（最多多等一个刷新周期），其余情况与 51 相同；带计数和车上对照开关。51 四个窗口里约一成已解码帧被退回是这项的依据。主机上证明了选择逻辑和接线，画面是否更顺未验证。 |
| B2b | 已提交（主题 “fix: count an extra picture only when it is really submitted”） | B2 独立审查 P2：`paced` 原来在策略放行时就计数，渲染门之后拒绝的也被算进去。改为实际以渲染方式释放成功才计；被拒绝的计入 `superseded`，释放失败的不计。提交哪些画面没有变。真实解码器输出循环上先 RED（3 项）后 GREEN。 |
| B（分配） | 查过，未改 | 视频每帧两个数组约占回收量一半，受本地库接口限制去不掉；另一半没有归因，需要设备上的分配跟踪。 |
| 现场数据 | 已读入 | 晚间两段 51 基线（PID 4317，用户确认都是静态听歌）在任务 `inputs/field51-evening-20261209-6b9589949d17`；早间两段（PID 10897）内容未经用户确认，仍按未知处理。 |

## 52 源码候选的收口状态（2026-12-09，M5）

代码在 B2b 的提交（“fix: count an extra picture only when it is really submitted”）处定稿，之后只有文档提交。没有推送、没有上传、没有构建 APK、没有连接或操作车机；车上仍是 51。

最终源码上的完整主机检查（M5，JDK 25，Robolectric sdk 29，日志和结果在任务 `output/final/`）：

- `:shared:testDebugUnitTest`：177 个类 1014 项，0 失败、0 错误、4 跳过。
- `:common:testDebugUnitTest`：94 个类 593 项，0 失败、0 错误、36 跳过。
- `:mobile:lintGeelyUsb`：0 错误，6 条警告（与之前记录的数量相同，本轮没有逐条比对内容）。
- 版本 recipe：带 `scripts/geely-nativefix-52.init.gradle` 处理 `geelyUsb` 清单，得到 versionCode 52、versionName `1.2.19-NATIVEFIX`。只处理了清单，没有打包。

shared 的测试在 M5 上通过，依赖主机测试用的 init 脚本把测试 JVM 的临时目录指到一个不经过符号链接的路径；产品里的路径校验没有为此改动。旧 Mac 上两项 `dalvik_cache_alias` 失败的历史记录不变。

独立审查的情况：B1 的两项 P2 已修（B1b），复审结论是在代码和主机范围内闭环、没有新的 P1/P2；B2 的一项 P2 和一项记录 P3 已修（B2b），复审结论同样是闭环、没有新的 P1/P2；复审另提的一句文字（`paced` 为 0 能说明什么）已改，产品未动。A4 的审查没有 P1/P2。

交给 Windows 的事项，按顺序：核对并转推这个分支；用 52 的 recipe 完整构建；按既有门禁验包（同签名、API18、DEX035、78 项受保护内容、三个 helper）；分发。这些都没有在 Mac 上做。

装车之后才能回答的问题，都还没有答案：

1. H53 报告的输出延迟是多少，B1 在这台车上是否起作用（读 `outputLatency=`）。
2. 手机对更晚的播放位置如何反应，口型偏差有没有变化。需要外部设备同时拍屏和录音，有、无 `audio-raw-head-feedback.enabled` 各测几次。
3. 多提交的那张画面是否真的被显示（读 `paced=`、`pacePeriodUs=`，再用拍屏确认），持续运动画面是否更顺，触控延迟有没有可感知的变化。需要有、无 `video-newest-output-only.enabled` 的同内容对照。现有四段现场数据都不足以作为持续运动场景的验收证据：晚间两段是静态听歌，早间两段内容未知。
4. A1/A1b：H53 的外部存储状态是否让取证正常进入 `RUNNING`（见下方 A1 的只读核对）。
5. A2、A4 的界面：失败提示和重建后的首页需要实机 Gate 2。
6. 触控、USB、冷启动和长时间使用，52 都没有测过。

A1 实际跑过的检查（Mac，主机）：定向 14 个类 99 项先行通过；最终源码完整 `:common:testDebugUnitTest` 558 项、0 失败、0 错误、36 跳过，`:mobile:lintGeelyUsb` 通过。shared 本片未改动、未重跑，此前两项 Mac `dalvik_cache_alias` 失败的事实不变。没有 API18 设备或 H53 结果。

A1 装车后第一步只读核对（由协调者在获得停车确认后执行，本会话不操作车机）：能力报告里 `startup=RUNNING`、`storageWait` 为 `attempts=1`、`budgetState` 不是 `SCAN_UNKNOWN`；并记录 `EXTERNAL_STORAGE`、`/sdcard` 是否为链接及 `Environment` 状态。如果 H53 的主存储长期报告非 `mounted`，52 会停在 `WAITING_STORAGE` 而 51 会直接运行，这是本片引入的行为差异，需要实车事实确认。A1b 之后同理：若 H53 在已挂载时 `getExternalFilesDir(null)` 长期返回 null，52 会停在 `WAITING_STORAGE:SCAN_UNKNOWN:external_files_dir:unavailable`；装车后只读核对时一并看 `startup` 字段。

# 当前增量：43后测试隔离修补（2026-12-09）

root追加授权仅修改HostRevealReevaluationTest及唯一10/20/90。43产品源码继续冻结。本次已用现有真实换手机动作+PausedExecutorService取得旧After确定RED（业务断言通过，收尾PendingClose非空），随后只修fixture资源/worker/UI-release屏障，原业务断言全部保留。Mac本类与相邻生命周期41项0失败0跳过；root将按原Windows完整路径重跑，并安排独立test review。不能据此把原Windows550/22fail/40skip直接记为已全部消除。

本次提交后再次停止全部源码/文档/Git写入，等待root完整回归。下方43源码交付/550项Mac通过等段落是各自固定HEAD的历史证据；本次增量不改变App生产逻辑或预算、D1关闭门。

# 当前续接摘要（2026-12-09，实施已收口，等待最终独立验包/实车）

实施与Mac验证已收口：统一报告/audio预算、音频异步准入/32容量请求、报告取消关闭、D1等待者/重建观察/超时重入、旧fixture隔离与启动事实优先全部完成。最后跨平台小切片去掉audio每request重复状态全扫，保留全部reserve/target floor和5秒周期sample；32回调使用有依据的15秒consumer deadline且仍全部完成/writer0，500ms SETUP不等待门保持。

最新同源码Mac完整common550项、0失败0错误36跳过；Geely宿主lint通过。shared沿同共享源码最近完整962项，仅2个已知Mac dalvik_cache_alias失败4跳过，未放宽路径安全；Windows最终完整门/API18/签名/包体/分发与H53实车由协调者继续。当前无新增已知未修实现P2；没有把主机结果写成实车改善。最终HEAD、bundle、SHA、完整原件见Mac task/output/BUDGET-IMPLEMENTATION-RESULT.json及Windows Dtemp副本。交付后本agent停止全部产品/文档/Git写入，避免协调者构建时HEAD漂移。


独立规格/代码复验、Windows最终完整门与APK/API18/同签名/包体/OSS、H53实车仍由协调者分别完成；不把源码提交或主机指标当装车验收。历史失败与旧续接段落保留，下方早期“未开始/待D1”均是其对应提交时的记录，当前状态以本摘要及文末最终续接为准。

# 进度与续接

更新时间：2026-12-08（第一批）。分支 `codex/app-performance-20261208`，基线 `166e9b3`。未 push，未联系车机，未构建 APK。

## 已提交切片

| commit | 切片 | 内容 |
|---|---|---|
| f85659b | S0 | 需求/架构/计划（10-intent） |
| 29fef02 | S1 | D1 复现测试（生产路径，死局成立） |
| 621a999 | S3a | 会话日志轮转改 rename 级联 + 真实类测试 |
| a9ddff3 | S4 | 玻璃 light 模糊去掉全尺寸定点临时数组 + 逐字节等价测试 |
| 4107ee8 | S6（部分） | Picnic 三个数据文件对所有 geelyUsb 包排除 |
| 18e3ce6 | S9（部分） | `scripts/geely-perf-51.init.gradle`（51 / 1.2.18-PERF） |
| 895446f | — | 90-evidence 首批证据 |
| 本次 | S2 | D1 交互方案 + 590/720 原型用例；本文件 |

## 当前状态

- D1：已复现；交互方案和原型已出，**等待 Windows Gate1 视觉审核**。业务未接入，复现测试里的 DEAD END 断言仍然成立（缺陷仍在）。Gate1 为实现者自查之外的独立审核，尚未执行。
- P1：轮转已改。音频线程和主线程剩余同步写未改（见 90-evidence）。
- P4：light 模糊已改。缓存键未动。
- P3：Picnic 已改构建定义，中间产物已核对。Media3、语言裁剪未做。
- P2、诊断预算收口、四项新增调查：未开始。

## 本批实际跑过的测试（Mac，主机）

- `UncleanTeardownDeadEndReproTest` 3、`SessionLogRotationTest` 8、`AsyncDiagnosticLogTest` 2、`CarPlayCloseGateTest` 2：通过。
- `DiPlayGlass*` 13 个类（含新 `DiPlayGlassBlurEquivalenceTest` 4）：通过，`DiPlayGlassCancelProbe` 2 项按设计跳过。
- `DiPlayNativeRenderCapture`：设置 `DIPLAY_RENDER_OUT` 时 11 项选中用例通过并出图；不设置时整类跳过。
- `:mobile:mergeGeelyUsbJavaResource`、`:mobile:help`（含 51 init script）：成功。
- **没有跑**：完整 `:shared:testDebugUnitTest`、完整 `:common:testDebugUnitTest`、lint、`assemble`。shared 两项 `/var` 旧失败未核对。

## 下一步（按顺序）

1. 跑完整 common/shared 单测，与基线核对 shared 两项旧失败。
2. S7 四项新增定向调查，各自成节写入 90-evidence：开机无线连接分段、帧率（宣告 `maxFPS`/解码/投递）、音画同步时间基、USB 建立（`GeelyUsbRuntimeHelper` 固定等待是否在已就绪路径上）。
3. S3b：音频线程剩余同步写；先用真实类确认“入队后 close 丢行”，再决定异步化方式。
4. S5：P2 锁内 TRACE，保持日志语义。
5. S6：Media3 变体清单移除、语言过滤（保留六语言）。
6. Gate1 通过后 S8：D1 业务接入，把复现测试的 DEAD END 断言换成恢复契约，补晚完成/永久失败/配置变化/取消/重复/后台停止回调/代次失效。
7. S9：P4 缓存键评估、诊断预算、README/BUILD/变更说明。

## 已知注意事项

- `CarPlayBackgroundSession.stopping` 是进程级且 `clear()` 不复位；涉及它的测试要自己复位（见复现测试 `resetStopGate`）。
- Gradle 不把环境变量当测试输入：换 `DIPLAY_RENDER_MODE` 重渲染要加 `--rerun`。
- Mac 上 `gradlew` 无执行位，用 `bash ./gradlew --offline`，环境变量指定 SDK，不建 local.properties。

## 第二批接续（当前 Codex / Mac SSH）

- 已核验 HEAD 05d0722、分支及干净工作区；Windows 产品目录只读。
- 已读 FEEDBACK-PHASE02、日志/玻璃/独立 UI 审核；第一版 Gate1 未通过，业务尚未接入。
- S2 v2：修正动作契约/层级、切换解释及 D1 专属诊断；原生主机 matrix 两模式各32张已成功，含1.3字级与诊断。独立 Gate1 待复验；业务尚未接入。
- Windows 首批 51 APK 5,406,686B / SHA 0339fbb9…96bcd 仅首批验证；没有推送、OSS、车辆操作。
- 当前下一步：交付 Gate1 v2 复验材料，再继续不依赖 UI 的 S3b/S5/S6/S7/S9；Gate1 通过后 S8。

- S6 第二批：geelyUsb 独立 Media3 播放器 manifest 根移除、variant-scoped 六语言 localeFilters 已实现；Mac processGeelyUsbResources + processDebugMainManifest 成功，合并 manifest 中 Geely 无该 Activity、debug 保留。实际 DEX/包体由 Windows 最终构建确认。

- D1 属主前置：真实 executor 晚终止 RED 成立；Controller 分离资源结论与 executor 当前终止状态。CarPlayCloseGateTest 4项、旧死局复现3项全过，资源失败仍不得开门。D1 首页/BackgroundSession 回调尚未接入。

- Gate1 v2 fresh 复验指出 releasing 诊断须区分当前与后续动作，v3 已修条件文案，重渲染进行中。D1 业务仍等待复验。

- S5：EventSendStats 五秒窗口先做固定快照，完整字符串锁外格式化；TRACE逐条语义不动。Mac EventSendStatsTest 2项通过。

- S7：四项独立调查与保留原因已写入90-evidence；新增当前MAIN TextureView固定五秒窗口及Controller单调阶段观察时间，保持媒体/超时策略。Mac TextureUpdateStats2、连接诊断3、CloseGate4共10项通过。Gate1 v3 经协调者fresh复验通过，下一步S8真实D1业务；预算尚未实现。

## 第二批安全续接点（2026-12-09，S8已本地实现/主机验证，待独立审查）

- 最新已完成切片：706f7c5/v3 51d5601 为 D1设计复验；78a9182为Geely资源/六语言过滤；2721de5为锁外统计格式化；b74a9ca为纹理更新与单调连接阶段观察。289fc52的晚executor放行已在本次撤回，不能继续引用其“晚执行器已解决”结论。
- S8本次：进程级PendingClose保留原owner/controller/transport与阶段；stop失败显式false，调用方成功续程须检查结果。已暂停可检查/明确退出，退出独立于teardown队列。新意图/设置/重建不得开新owner；慢资源最终完整成功可以回idle，但executor最终超时仍保持失败。
- 有效真实资源反例：USB session/USBMUX driver延迟握手，旧资源快照后晚发布mux；289源码RED，当前保守结论GREEN。测试只通过driver边界控制时序，真实pipe/handshake/reader不替换；未跑后续MFi/整车USB。
- 最后顺序验证日志 task/output/d1-delivery-verification.log：六个相邻类45项零失败（D1 8、CloseGate5、Home10、Reveal7、Startup9、PmHostReady6），然后两模式各7个原生render测试全部通过；同一源码84张业务态图，未触车机。Gate2新独立复验待协调者，不能写已通过。
- 图由真实stopSessionInPlace/homeModel驱动生产Views；zh两高度/两transport/两状态/默认和1.3字级/诊断，另en/ar/ru/es/uk的590大字代表页。仅SDK29主机字体，API18/H53未验。
- Mac仅本地提交，未push、未合main、未构建分发APK、未OSS、未车辆操作。Windows最终构建/六语言实包/Media3 DEX/完整测试/lint/API18验包由协调者执行。

### 必须继续的工作

1. 协调者对本次固定diff做新的独立代码审查及业务态Gate2复验；按问题修复并重跑受影响检查。
2. S9统一诊断预算尚未开始写。已读取Windows独立方案 APP-PERF-BUDGET-DESIGN-REVIEW.md，不能只加目录cap。沿当前ForensicsRuntime唯一Store的reserve(bytes, emptyList, purpose, evictable=false)，common有界可撤销外部输出provider注入shared；历史report/audio动态actual只读计入，外部分区floor、不可读fail-closed、writer关闭确认与generation交接必须一起覆盖。不要假设三流并发上限，不删除旧证据。见该报告与10-intent，实施前补小契约ADR。
3. P1剩余原同步关键行保留，不能搬进丢最旧队列后称持久语义不变；P4跨版本键保留，有证据理由见90-evidence。四项性能均已各自成节，不称实车变快。
4. 自然README/BUILD/当日变更记录尚未收尾；须反映预算实际实现与所有限制，不能写成全部优化已完成。
5. 完整common/shared测试、lint及shared两个/var基线问题尚未在本批跑；下一批一次运行，按事实区分失败/跳过，不放宽路径安全。

执行入口仍为当前Codex SSH，不声称Fable或Mac Codex CLI在运行；只在指定Mac工作树继续。Windows辅助脚本D:/temp/carplay-disconnect-20261204/codex-mac-perf-remote.py使用规范DPAPI/known_hosts/指纹与身份核验；所有产品编辑只在Mac。无AI凭据复制或新登录。

## S9安全续接点（2026-12-09）

- 唯一产品写入者：当前Codex SSH预算实施agent；固定起点7940684。不另开AI客户端、不push、不碰Windows产品目录、车辆或OSS。
- 已做：ExternalDiagnosticOutputs/共享provider/报告与音频重绑；历史动态只读扫描、完整reservation、外部分区floor/块、失败close保owner、diskworker准入。shared/common方向保持。ADR-0016已补小契约；README/BUILD/12-09变更说明按实际候选与限制收尾。
- 已测：预算新用例及邻近7类全过；完整common538含56既有跨fixture失败36skip，shared962含2个已知Mac别名失败4skip。库级lint未过（如90-evidence），宿主Geely门待跑。XML/log保全task/output/budget-full-modules*。
- 继续：先本地提交S9，协调者可独立审查固定diff；再复现并修复shutdown成功stopWaiters、重建观察接续两项D1规格。跨fixture根因等只读顾问证据，不改生产clear求绿。最终完整common、Geely lint、WindowsAPK/API18门和实车仍待完成。

## S8规格修补续接

S9本地946a659；两个D1生产P2已通过真实RED→12项GREEN，源码仅补shutdown的本批stop完成和onStart现状回放/已成功处理。下一步按顾问证据修DiPlayStartup Boolean反射fixture、DisplaySize真实清理，然后复跑完整门。S9独立复核指出音频同步准入2s会卡SETUP，已认可改同worker有界32异步request/onReady，未获准入包跳过计数、close-before-ready关闭晚writer，不开线程/包队列。此项仍待实现，不可分发。

## 实施收口（源码冻结，2026-12-09）

- S9第一提交946a659；D1两规格eabd4f4；旧fixture f85b7c3；异步/有界e5e705d；D1超时重入dc9c8ef；满队列报告取消894f610；启动事实优先与真实barrier为本次收口提交。
- 新增范围已按独立审查逐项收口，不再有未实施的预算旁路或D1已知P2。默认预算256MiB/hard3GB/free>=512MiB，旧超限/未知拒绝，API18已知路径保证与API29/SAF界限如ADR-0016。
- 音频request/onReady无控制等待，无包队列，ready前跳过计数；关闭失败保旧owner/全额债务。报告中断已交付output由后台caller直接close，不走可能拒绝的业务queue。原音频flush/close不增加fd.sync。
- 主机最新验证入口：task/output/{final-full-modules.log,report-interrupt-green.log,startup-priority-regression.log}，最终整套重跑另写final-verification.log。全部原始RED/XML保留。Windows独立原58/58及D1复验由协调者提供，最终新head仍需验。
- 待协调者：最终固定diff质量/S9复验；Windows全量、构建及API18/DEX035/签名/认证/native/helper/六语言/包体门，按授权OSS分发；用户明早实车。Mac不push、不构建最终APK、不云、不操作车机。

## 最终交付边界（2026-12-09）

- 最新Mac命令：完整common550/0fail/0error/36skip及mobile:lintGeelyUsb成功；最终原件final-crossplatform-verification.log、final-crossplatform-results.zip。此前shared962的2个Mac路径别名失败/4skip保留，未以排除/宽松路径规则消除。
- Windows独立复核原58预算、eabd两规格12、dc9目标38均已有结果；root当前另对Windows最终新HEAD全量、APK及API18做最后门，结果只写Dtemp，不再为自指HEAD追加仓库提交。最终独立结论由协调者报告，不等同用户/实车验收。
- 所有源码/说明在本次一次提交完成；后续无产品/文档/Git写入。未push/合main、未构建Mac分发APK、未OSS、未连接/安装/重连/重启车机。

## HostReveal fixture确定性隔离修补

- Windows43原完整门common550/22fail/40skip保全，shared962/0fail/6skip及Geely lint结果由root记录；单类7/7通过表明窗口依赖，未把22项判为生产Bug。
- 唯一真实producer现第4换手机用例，在旧After未等Host teardown/UI release时留PendingClose。受控暂停真实Host单线程清理任务，旧After后置断言确定1/1 RED；原应用断言未改。
- fixture先关闭/确认Controller；对本次Host graceful shutdown执行器（Paused先runAll）并await真实结束，再idle main执行completeClose/stop结果/recreate；若替换Host存在，同样确认其资源/worker后销毁；最后才clear测试绑定。保留PendingClose/isStopping/hasSession无残留断言，不强制null生产字段，不延长2秒、不fork。
- Mac host-reveal-fixture-green.log：HostReveal7、HostStartup9、PmHostReady6、ManualHotspot4、UncleanTeardown15，共41/41，0skip。原件host-reveal-fixture-red.log/xml及green-results.zip。Windows完整新鲜验证与独立test review待root执行，主机结果不代替实车。


## Windows 52 交付（2026-12-09）

M5 最终构建源 `17fc4d1` 已在 Windows 构建验包，shared1014/common593 零失败、47跳过，Lint零错误6警告；源码已推送对应开发分支，实际 APK `2adc4a62ac67` 已上传 OSS，匿名完整下载核验通过。完整身份、兼容性检查范围和待验项目见[52 发布记录](../../../RELEASE-52-20261209.md)。之后仅更新交付文档，不改变已构建产品。52 未装车；上述 M5 阶段的“未构建/未推送”按当时状态保留。


## Windows53交付（2026-12-10）

固定M5最终源51cdea5（产品e93d72c）已由Windows构建验包：shared1037/common594零失败、47跳过，Lint0错误6警告。实际APK e1b45720199d，源码已推送开发分支、APK已上传OSS，匿名完整下载校验一致。产品独审无未关闭P1/P2，W1 watcher测试精度限制保留；C1仍仅诊断。完整身份、验证和待实车范围见[53发布记录](../../../RELEASE-53-20261210.md)。后续只改交付文档与recipe注释，执行体未变；53未装车，实车仍52。


## 54 Wi-Fi 启动（2026-12-10，M5，源码候选已本地提交，待 Windows 构建）

起点：HEAD `892f2eb`（Windows 53 交付头），工作区干净。车上仍是 52，53 未装车。本轮无车机、云端、推送授权；音画只维持 53 的诊断。

**需求**：再缩短一段无线建链里与无线电无关的固定等待，不改变协议允许的节奏，不动 goodbye（三轮各 1 秒）、宣告（两次相隔 1 秒）、第三次探测后的观察窗、冲突后的退让和 throttle、关闭/恢复的状态门。

**架构结论**：属主是 `vendor/jmdns` 的探测任务（`tasks/state/Prober`）和实例状态（`JmDNSImpl`、`DNSStatefulObject`）。`CarPlayBonjour.start` 在蓝牙之前同线程创建响应器并注册服务后立即返回，不等响应器成熟；因此不在 `CarPlayController` 加补丁、不加线程、不加第二条快路径。

**根因假设（W3）**：上游 `Prober.start` 用"主机已宣告"区分两种节奏，而"未宣告"既是冲突后的状态，也是刚创建实例的状态，所以每个新响应器都按冲突后的 1 秒间隔探测三次、再宣告两次，约 5 秒后才应答自己的服务。主机实测（真实 IPv4 组播出口）：修改前探测 1030/2029/3034 ms、宣告 4038/5047 ms；修改后探测 142/398/653 ms、宣告 1665/2674 ms。

**第一版候选（未提交）及独立审查 P2**：第一版在 `JmDNSImpl` 加"尚未争用"标志，由 `handleQuery`/`handleResponse` 末尾和 `__recover` 置否。独立审查（`inputs/review54-owner-p2-20261210`）证明这是错的：`DNSRecord.Address.handleQuery` 先回退状态、清掉 owner，标志要等 `ioLock`/`startResponder` 之后才写；其间另一线程的 `registerService → startProber` 可认领刚释放的主机并读到"尚未争用"，于是冲突后的重新探测走了快节奏（探针 73/150/166 ms，周期 250；`892f2eb` 上恒为 1000/1000）。审查结论成立，属于本轮改动引入的问题，计为同一假设下第一次修改失败。

**修正假设（同一假设下第二次、也是最后一次修改）**：撤销"首次资格"必须和"释放 owner"是同一步。真正释放 owner 的唯一位置是 `DNSStatefulObject.DefaultImplementation.revertState()`，库里只有四个冲突分支调用它。在该方法里、清 owner 之前把所属实例标为已争用，删去外层两处事后调用；`recover()` 的标记提前到 `cancelState()` 之前。标志只会由真变假。若此修正仍被验证否定，按 `892f2eb` 基线只撤自己的改动并重新取证，不做第三次盲改。

**计划**：(1) 把审查的交错反例写成入库回归，在第一版上先失败；(2) 按修正假设改；(3) 补齐首次快、冲突/恢复慢、已宣告实例新服务、观察窗与宣告间隔、可查询、关闭的回归，并原样执行审查探针；(4) 受影响回归与本地提交，公开固定 HEAD；(5) 54 recipe、文档、完整 shared/common/Lint。

**已知并保留的上游行为（不在本轮修）**：throttle 是 5 秒内第 10 次起改 1 秒间隔，不等于 RFC 6762 §8.1 的"10 秒 15 次冲突后等 5 秒"；`DNSRecord.Service.handleQuery` 的 tie-loss 分支外层要求已在宣告、内层要求仍在探测，二者不能同时成立；主机已宣告后服务应答冲突的重新探测仍走上游快分支。不得据此写成"完整符合 RFC"。

**结果（同日）**：修正假设一次通过，没有触发熔断。产品提交 `7303ddb`（`vendor/jmdns` 的 `Prober`、`JmDNSImpl`、`DNSStatefulObject`，回归 `InterfaceMdnsStartupTest` 9 项），其后只有文档和 `scripts/geely-wifistart-54.init.gradle`（54 / `1.2.21-WIFISTART`）。同一组测试在 `892f2eb` 上 3 项失败、第一版上 2 项失败、修正后全过；审查的探针原样执行三次均为 1000/1000。完整主机检查 shared 1046 / common 594 零失败（跳过 4 / 36），Lint 0 错误 6 警告。证据和结论等级见 `90-evidence.md` 同日 54 一节。

**剩余（不在 M5 授权内）**：对最终差异的新一轮独立审查；Windows 构建、验包（API18、DEX035、签名、受保护资产）和分发；实车对照。未推送、未上传、未组装 APK、未操作车机。车上仍是 52。

**不能写成结论的**：车上连接快了多少、冷启动省了几秒、抖音声画已解决。另：mDNS 主机测试在开发用的 Mac 上会把测试报文发到局域网（53 的测试已经发过），已改用测试服务类型并更正注释，没有改测试 JVM 参数；Windows 构建机是否外发未核对。

**独立审查收口（同日）**：产品的 owner P2 已由独立复核关闭（与 `7303ddb` 逐字节一致的源码，同一反例三次 1000/1000）。随后的测试审查提了两条 P2、一条 P3，都是测试自身的问题，都成立，已在 `73c8649` 修正：关闭用例无论如何都关闭响应器；交错用例的处理线程无条件放行、等待并把异常带回；新增“最后一次探测之后、第一次宣告之前收到冲突”的回归。`InterfaceMdnsStartupTest` 现为 13 项。措辞修订 `67926c0`（`Prober.java` 只改注释）。本轮没有改产品行为，不计入产品假设的修改次数。

**最终主机检查（在 `67926c0` 上）**：shared 1050 / common 594 零失败，跳过 4 / 36（合计 40，没有变化），Lint 0 错误 6 警告。此前在 `7303ddb` 上的 1046 项是中间结果。

**剩余**：测试修订和措辞修订的新一轮独立审查；Windows 构建、验包和分发；实车对照。仍未推送、未上传、未组装 APK、未操作车机；车上仍是 52，抖音声画未解决。


## Windows54交付（2026-12-10）

固定源67926c0（产品7303ddb，测试73c8649）由Windows构建验包：1050+594项零失败、47跳过，startup13项0跳过，Lint0错误6警告；M5最终同1644项/40跳过。产品、正式测试和实际APK独审均完成。APK0368f045616d已上传OSS并匿名完整下载核SHA，源码已推送开发分支；M5文档头820cc4f及之后交付说明未改产品、测试或recipe。真实单机SocketListener QU对照约5.2秒→2.8秒不外推车上省时。现车仍52，54未装车，音画问题未修复。此前M5阶段的“未构建/未推送/待独审”保留其当时状态，以本节当前交付为准。身份和验证范围见[54发布记录](../../../RELEASE-54-20261210.md)。

## 55 连接计时与 ANW 轮询（2026-12-11，M5，工作区改动未提交，待 Windows 取回）

起点：M5 HEAD `820cc4f`，工作区干净。Windows 交付头 `a80bd6b` 与它只差交付文档，本轮没有为此动 Git。车上是 54。本轮无车机、提交、推送、上传授权，也不建新配方。需求、架构、计划和假设在编码前写入 `10-intent.md` 的 55 一节。

**做了什么**

- 连接计时：新增 `shared/orchestration/ConnectionTimeline.kt`（模型）和 `common/ConnectionTimingLog.kt`（落盘入口）；`CarPlayController`、`AirPlaySession`（新增 `onFirstControlRequest`）、`CarPlayHostActivity` 在已有的状态、阶段和回调处记事件；`DiagnosticRedactor` 增加计时行白名单。事件、字段和读法见 `90-evidence.md` 12 月 11 日一节。原有 `CONNECTION_DIAGNOSTIC` 行没有改。
- ANW 轮询：`AnwConnectPolling`，默认请求后头 2 秒每 250 毫秒查一次、之后 1 秒；`CarPlayRuntimeConfig.anwLegacyConnectPolling` 由对照文件 `anw-connect-poll-1s.enabled` 置真，恢复原节奏。15 秒上限、取消、Binder 超时、槽位释放都没有动。没有新增设置界面。

**假设与结果**：H1（计时起点放在请求、首帧与揭示分开记）和 H2（多等的是查询间隔）各一次修改通过，没有触发熔断。为不改动既有反射测试所依赖的签名，`startConnection(Boolean)`、`restartCarPlay(String)`、`wirelessSessionListener(Int)` 保持原样。（最初 `createMediaSink` 多了一个参数；审查后的修订把它恢复成原签名，那一处反射调用也恢复，见下“独立审查后的修订”。）

**没有做、不能写成结论的**

- 没有任何车上数据。主机上量到的只有 ANW 查询间隔本身的代价（替身服务，回复无延迟）；本车很可能走标准 RFCOMM，那样 ANW 这一项对本车不生效。
- 不得写成连接快了多少。计时本身不改变连接快慢。
- 屏幕物理亮出画面的时刻量不到，`texture_first_update`、`revealed` 是软件代理。
- 控制器内部的无线重启（`reconnectIphone`，宿主目前没有调用）：画面事件的归属已在审查后修正并有集成回归（见下）。旧一轮迟到的**状态**回调（`onStatus`、隧道就绪）此时仍可能记到新一轮上，未处理。
- `AGENTS.md`、`docs/CHANGES-*.md`、构建配方没有更新，留给 Windows 交付时一并处理。

**剩余**：独立审查；Windows 取回补丁后构建、验包；装车后读 `files/logs/diplay.log` 及归档里的 `CONNECTION_TIMING` 行，先确认 `backend=`，再看 `totalMs`、`firstFrameMs`、`revealMs` 和各阶段。

**主机检查（工作区改动上，审查前那一版）**：shared 1064 / common 601 零失败，跳过 4 / 36（没有变化），Lint 0 错误 6 警告。交付物在任务目录：`NATIVE-CONNECTION-TIMING-55-RESULT.json` 和 `NATIVE-CONNECTION-TIMING-55.patch`（相对 `820cc4f` 的 `git diff --binary`，含新增文件）；两者已随下一小节重做。

### 独立审查后的修订（2026-12-11 同日，M5，仍未提交）

Windows 侧独立审查提出 P2-1、P2-2 和口径问题 3、4。基线：本小节开始时的工作区就是上面那一版（11 个已改、5 个未跟踪文件，另存一份用于对照）；宿主和控制器文件与审查快照的短哈希不同，逐项按实际文件核实。四项都成立。根因假设、改法归属在 `10-intent.md` 同名小节，复现与验证在 `90-evidence.md` 同名小节。每项都是先在未改的代码上复现、一次修改通过。

- **P2-1**：画面事件改为按 sink 的主画面流 epoch 归属。新增 `MainStreamTiming`、sink 的 `MainStreamObserver` 和 `readyMainStreamEpoch()`；控制器交给 AirPlay 服务的媒体处理器按轮次包一层（`timedMedia`）。宿主的 `createMediaSink` 恢复原签名，接管后台会话时不再捕获记录。
- **P2-2**：`ConnectionTimingLog.release` 取代 `detach` ＋ 宿主自己的 `close`：关闭排在该日志已排队的行之后，由写线程执行。
- **口径 3**：`restartCarPlay` 先递增代次再开记录。
- **口径 4**：`revealed` 移到两个首页面板设为不可见之后，文字改为“视图状态已变”。

**这一轮新增或改动的文件**（相对上面那一版）：改 `CarPlayHostActivity.kt`、`CarPlayController.kt`、`AndroidMediaSink.kt`（新进入改动清单）、`ConnectionTimeline.kt`、`ConnectionTimingLog.kt`、`ConnectionTimelineTest.kt`、`ConnectionTimingLogTest.kt`、`HostConnectionTimingTest.kt`；新增 `HostInternalRetryTimingTest.kt`；`CarPlayConnectionDiagnosticLogTest.kt` 恢复到与 `820cc4f` 相同，退出改动清单。

**仍然不能写成结论的**（在上面那几条之外）

- 全部是主机 JVM 上的结果（Robolectric）。车上没有任何一行 `CONNECTION_TIMING`；API 18 上的运行没有验证；没有构建 APK。
- 内部重试的集成回归里，控制器的建链工作被挂起、不碰热点和蓝牙，流的建立走的是控制器给这一轮的媒体处理器加测试替身引擎，画面由 sink 自己的按 epoch 回调产生。它证明的是记录归属，不是车上真的重试过。宿主目前没有调用 `reconnectIphone`，这条路径在现有产品流程里走不到。
- 所有 Activity 的会话日志句柄指向同一个路径 `files/logs/diplay.log`。“旧 Activity 排队的行只写进旧句柄、不改投新句柄”有测试；这些行在磁盘上落在哪个文件取决于该路径的轮转，新 Activity 先重置日志时它们会出现在新一份 `diplay.log` 里（行内有 `attempt` 编号，不会混淆归属）。
- 关闭改为排队后，旧 Activity 的句柄不再在 `onDestroy` 那一刻关闭，而是等写线程写完排在前面的计时行；这段时间里旧 Activity 的其他迟到写入仍能写进去。正常情况下是毫秒级，存储卡住时会更长。
- `revealed`、`texture_first_update`、`displayed` 都是软件代理，不是面板上的像素。
- 本轮审查的修订尚未经独立复审；复审由 Windows 侧做。

**主机检查（修订后的工作区）**：shared 1067 / common 606 零失败、零错误，跳过 4 / 36（没有变化），Lint 0 错误 6 警告（同样的 6 条）。任务目录里的 `NATIVE-CONNECTION-TIMING-55-RESULT.json` 和 `NATIVE-CONNECTION-TIMING-55.patch` 已按修订后的工作区重做。

**剩余**：Windows 复核本轮修订；取回补丁后构建、验包；装车后的读取步骤不变。

## Windows 接回 55 源码（2026-12-11）

用户授权继续优化连接并补齐实际连接耗时记录。本轮由 M5 原生 Fable 5.2 实现，Windows 接回相对 820cc4f 的最终补丁（SHA-256 6435af0e319bf342e51e591717bb284ccb673100afdb0614cfaaf7a1c66a69a8），与本地 a80bd6b 的三份工作记录无损合并；14 个产品/测试文件实际 SHA 均与 M5 最终结果一致，未暂存、未提交、未推送，未新增配方或 APK。

M5 最终主机回归 shared1067/common606，零失败/错误，40跳过；Lint零错误、6项既有警告。独立复审已核对最终哈希，无未关闭的已证实P1/P2。保留P3：极端存储阻塞并反复销毁Activity时待关闭元数据增长；媒体setup锁可能短暂影响计时读取；当前无产品调用者的reconnectIphone内部重试仍有旧run状态误记边界，未来启用须先修。时间线是软件事件，不是物理面板出光或声学测量，不得宣传车上已快了X秒。ANW只有主机替身服务测量；当前本车后端仍待新日志确认。

本日实际车机已于18:20:22覆盖安装54/1.2.21-WIFISTART，保留数据；截至18:28:57有同一无线连接持续feedback。约6.05秒仅为一轮controller创建到WirelessActive状态观察，未取得该轮MAIN首帧起止日志，不能视为点击到出画面总耗时。55源码尚未构建或装车，下一步为Windows构建验包，再按实际授权安排实车采集。


### 2026-12-12 56 / PARALLEL

目标是修复 55 的四项连接问题并并行准备 H53 无线连接。原厂热点和选中设备的读取可以重叠，服务先绑定，监听和蓝牙连接仍在热点就绪后进行。M5 完成 ANW 基础修复，Windows 集成并补充变延迟回归。M5 和 Windows 定向各 89 项通过，Windows 全量零失败、47 项跳过，Lint 0 错误。独立复核、APK 签名和 API18 静态检查、OSS 整包下载校验均通过。56 / d9c1fd006b5b 对应源码提交 `eec0c7c`，尚未装车。见 docs/RELEASE-56-20261212.md。

### 2026-12-12 57 / WAKE

- 起点 682ac9c，当前开发分支与远端一致。原工作区只有未跟踪的 docs/images/ 和 vehicle-native52-install-20261210/，不入库。用户要求先回归再提交推送，再编译验包并上传 OSS，装车另约。
- 56 的实测基线为 Windows 受控串行握手答复等约 100ms，两种新旧会话交错在 2 秒后错误请求拆除。其余问题按代码路径做失败测试。沿用单线程 iAP2 协议驱动、现有 Host 与控制器、原厂热点及有界日志，不改认证规则、mDNS 协议间隔、音画缓冲或固件。
- 分工与顺序：先用旧行为和可控时钟验证，再分别处理 iAP2 可唤醒接收与写完成、会话归属和重试、Bonjour 端点调度。主任务负责交接一次性认证校验结果、启动无进展保护、日志整合、回归和交付。每个范围先查行为与目标，再做质量审查。回退基线为 56，保持同包名和签名。
- 验收：排队等待消失且无空转，两个旧会话反例不再误重连，真实中断仍能恢复，启动校验不重复且身份变更失效，更新端点不排在旧重试后，停滞可退出并排除用户等待和已出画情形，区分入队、写完和真正显示。Windows 相关测试、全量回归、Lint 和独立审查通过后推送。由提交源码构建 57，验签、核对 API18、诊断和资产并下载 OSS 整包复核。实车速度与稳定性待用户到车后验证。

57 构建源码 `a0e6ea1` 已推送到既有开发分支。Windows 共 1748 项（shared 1112，common 636），通过 1701 项，跳过 47 项，失败和错误均为 0。比 56 新增 56 项，未移除原有用例，也未新增跳过。Lint 0 错误，6 个既有警告。 APK `b558a6b28307` 通过签名、资产和 API18 静态检查，OSS 匿名整包下载一致。未装车。见 docs/RELEASE-57-20261212.md。
