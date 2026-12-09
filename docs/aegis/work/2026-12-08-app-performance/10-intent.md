# 2026-12-08 App 性能与恢复出口：需求、架构结论与开发计划

本目录是本轮唯一的过程记录：`10-intent.md`（需求/架构/计划/验收）、`20-checkpoint.md`（切片进度与续接）、`90-evidence.md`（复现、探针和测试证据）。任务目录里的 handoff 只做索引。

> **2026-12-09 续接（52 候选，原生 Mac Fable 实施）**：用户新目标是修复独立审查列出的问题，并实际确认/提高流畅度和有效帧率、解决“口型或节奏与声音不同步”及声音延迟。分支 `codex/native-repair-av-perf-20261209`，起点 `43819d1`（51 / 1.2.18-PERF 最终候选）。与 51 历史的区别：51 是按评估报告落实 D1、P1–P4 和统一预算；本轮是对 51 的审查问题做实际修复（切片 A），再按 Windows 采集的 51 实车基线做画面与音画修复（切片 B）。51 分支、APK 和下文全部历史段落保留原样，本轮内容集中在文末“52 续接”一节，仍用这三份文件，不另建台账。

## 基线、参照与授权

- 基线：`166e9b36aed65f45cb129bbcc2509474178e07e2`（50 / 1.2.17-UIFIX，业务 9e6cf04），分支 `codex/app-performance-20261208`，隔离 worktree。
- 参照：Fable 5.2 只读评估 `EVALUATION.md` / `MEASUREMENTS.json` 及其 `analysis/probes`（只读复用，不改原目录）；协调者复核边界 `rules/WINDOWS-REVIEW.md`。
- 授权：Mac 实现、本地验证、本地提交。不连接/安装/操作车机，不 push（等 Windows 独立审查后由协调者通知），不合 main，不建 PR，不制作最终分发 APK。Windows 负责独立审查、主构建、验包和 OSS。
- 原生 Fable 第一批已完成且额度耗尽；本阶段按协调者明确更新的调度，由当前 Codex 开发 agent 经 SSH 在同一 Mac 工作树继续。不启动其他 AI CLI、不复制 AI 凭据。
- 不变量：package、签名、认证资产边界、API18/单 DEX 035、HUD、导航/音乐独立音量、原厂永久 5GHz 维护、USB 充电保护（真实模式读取/lease/nonce/namespace）、无双 owner。

## 目标与不做

目标：按评估报告落实 D1、P1–P4 与诊断预算收口；对开机无线连接、实际帧率、音画同步、USB 建立速度四项各自给出“基线/证据 → 可优化点 → 实际改动或暂不改原因 → 验证 → 仍需实车项”。

不做：不重写音视频架构；不新增第二套自动重连 owner；不为连接快而统一缩短超时；不默认关闭 TRACE、不删除/截断/主动脱敏既有日志；不压缩玻璃底图；不裁 ABI；不删改现存用户日志/报告；不做大范围顺手重构。主机数据不写成 H53 提升比例。

## 架构结论（现有归属，沿用不新建框架）

| 事项 | 规范属主 | 结论 |
|---|---|---|
| D1 清理门 | `CarPlayHostActivity`（`restartCarPlay` / `stopSessionInPlace` / `shutdown`）＋ `CarPlayBackgroundSession` 停止门；首页由 `homeModel()` 派生 | fail-closed 方向正确，缺的是“未释放”这一明确状态及其出口。修复落在宿主清理路径和 `homeModel()`，复用现有 FAILED 卡，暂停状态显式退出走不排队的进程终止路径，不新增 owner。UI 接入等 Gate1。 |
| P1 日志 | `SessionLogFile`（写盘/轮转）、`AsyncDiagnosticLog` + `BoundedDiagnosticWriter`（有界异步） | 轮转在 `SessionLogFile` 内修；调用线程在宿主调用点修。保留 7 个归档、行内容、有界队列。 |
| P2 事件写锁 | `AirPlaySession.sendCommandLocked` / `trace()`、`EventSendStats` | 只减少锁内工作量，不改变记录语义。 |
| P3 体积 | `mobile/build.gradle.kts` 的 geelyUsb 变体、变体清单 | 构建定义变更；收益由 Windows 实际 APK 确认。 |
| P4 玻璃 | `DiPlayGlassKit.blur`、`DiPlayGlassDiskCache` | 先做等价的内存削减；缓存键只在指纹覆盖全部决定因素时才改。 |

D1停止完成语义已在S8更新ADR-0015；S9新增shared输出provider与common唯一Store归属契约，已更新ADR-0016。其余局部优化沿用现有边界。

## Change Necessity（逐项）

- **D1**：`code-change`。不改代码时，清理不干净后首页永久转圈且无出口（见 90-evidence 的复现测试）。最小边界：宿主三条清理路径的不干净分支 + `homeModel()` 一个阻断状态 + 停止门完成语义。
- **P1 轮转**：`code-change`。`rotate()` 在调用线程同步拷贝全部归档，属于实现方式问题，无配置可调。最小边界：`SessionLogFile.rotate()`。
- **P1 调用线程**：`code-change`，边界为宿主里把音频线程剩余同步写改走已有异步通道；主线程关键行是否异步在取证后决定（见切片 S3b）。
- **P2**：`code-change`（待 S5 取证后定具体形态）。若保持语义的办法收益不成立则 `no-change` 并记录原因。
- **P3 Picnic**：`docs/config-only`（构建定义）。Media3/语言裁剪为构建定义 + 变体清单，需 Windows 重建确认。
- **P4 blur**：`code-change`，边界 `DiPlayGlassKit.blur`，输出逐字节等价。
- **四项新增**：先取证；没有证据的不改，只补有界诊断。

## 开发顺序与切片

| 切片 | 内容 | 依赖 | 验证 |
|---|---|---|---|
| S0 | 本记录、基线测试核对 | — | 基线 4 个相关测试类通过 |
| S1 | D1 复现：真实 `restartCarPlay` / `stopSessionInPlace` / 停止门 / `homeModel()` 的不干净分支测试 | S0 | 复现测试在基线上稳定通过（证明死局存在） |
| S2 | D1 交互方案 + 590/720 原型（阻断/失败/正常，玻璃与简洁），写 `UI-GATE1-READY.json` | S1 | 原生渲染产物；等待 Windows Gate1 |
| S3a | P1 零拷贝轮转（rename 级联、失败回退拷贝、不丢唯一旧文件） | S0 | 真实类轮转/失败/并发测试；前后工作量探针 |
| S3b | P1 调用线程：音频线程剩余同步写改异步；关闭不丢已接受行；主线程项取证后定 | S3a | 真实类测试 |
| S4 | P4 blur 去临时 `IntArray`，逐字节等价（尺寸/边缘/取消） | S0 | 新旧实现对拍 + 既有 golden |
| S5 | P2 锁内 TRACE 工作量（保持日志语义） | S0 | `EventSendStats` 计时路径测试 |
| S6 | P3 Picnic 排除移出 quiet 条件；Media3 / 语言裁剪 | S0 | 构建定义审查；Windows 实包确认 |
| S7 | 四项新增定向调查与可落地改动（每项单独成节） | S0 | 各自测试/探针 |
| S8 | D1 业务接入（Gate1 通过后） | S2 + Gate1 | 复现测试翻转为回归测试；覆盖晚完成/永久失败/配置变化/取消/重复/后台停止回调/代次失效 |
| S9 | P4 缓存键、诊断预算收口、51 / 1.2.18-PERF recipe、README/BUILD/变更说明 | 前述 | 文档与实际一致 |

每个切片单独提交，commit 记入 `20-checkpoint.md`。

## 验收清单

1. D1：不干净清理后首页给出明确阻断原因和可用操作；fail-closed 保持（旧 owner 未释放时不开新属主）；上述七类时序均有回归测试；UI 经 Gate1 视觉审核。
2. P1：一次轮转不再整文件拷贝；rename 失败不丢唯一旧文件；归档数量 7、行内容不变；关闭不丢已接受行；队列有界。
3. P2：锁内工作量下降且日志记录语义不变；否则记录不实施原因。
4. P3：Picnic 三文件不进任何 geelyUsb 包；Media3/语言裁剪保留六语言与 fallback；实包数字由 Windows 给出。
5. P4：blur 输出逐字节一致，取消仍在行边界生效；预算上限不变。
6. 四项新增各有独立结论节。
7. Mac 自测结果与未执行项如实记录；shared 两项 `/var`→`/private/var` 旧失败与基线核对，不放宽路径安全。

## 四项新增：当前状态

四项定向调查已完成，实际改动、保留原因和实车待验项分别见`90-evidence.md`对应四节。以下为调查入口历史事实：

- 宣告帧率来自 `AirPlayInfoPlist` 的 `maxFPS`（`AirPlayDisplaySettings.sanitizeFps`）；视频线程 `queue.poll(5)`。
- USB 运行时 helper（`GeelyUsbRuntimeHelper.java`）内有 500 ms / 250 ms 固定等待和 50 ms 轮询，需核对已就绪路径是否会进入。
- 评估报告列出的各级连接超时未见互相冲突；本轮不以缩短超时作为手段。

## D1 交互方案（Gate1 待审，尚未接入业务）

范围是首页右侧主卡多两个状态，沿用现有卡片布局、状态标签、按钮样式和左侧 USB/Wi-Fi 栏，不新增页面，不改已验收的其他卡片。

| 状态 | 何时出现 | 卡片 | 文案（提议） | 操作 |
|---|---|---|---|---|
| 正在断开 | 断开/重连/切换后，旧连接仍在清理且未超过等待时间 | 现有“连接中”样式，无步骤列表 | 状态“正在断开”；标题“正在断开上一次连接”；正文“断开完成前，暂时不能切换连接方式或更换手机。” | 无按钮（没有可取消的东西）；诊断说明保留；USB/Wi-Fi 切换禁用 |
| 连接已暂停 | 清理被判不干净，或等待超时后仍未释放 | 现有“失败”样式，无步骤列表 | 状态“连接已暂停”；标题“上一次连接还没有完全断开”；正文“DiPlay 已暂停重新连接。断开完成前，暂时不能切换连接方式或更换手机。可再检查一次；或退出后，从车机桌面重新打开 DiPlay。” | 主按钮“再检查一次”；次按钮“退出 DiPlay”；诊断说明保留；USB/Wi-Fi 切换禁用；无线不显示手机行（“更换”会发起连接） |
| 正常 | 旧连接确认释放 | 现有空闲首页 | 不变 | 不变 |

行为约定（S8 实现时落实，原型不体现）：

- “再检查一次”只重新确认旧控制器是否已收尾；确认干净才释放属主、开门回空闲首页。不干净则停留在本状态。它不会在旧属主未释放时启动新连接。
- “退出 DiPlay”走现有 `shutdown(terminateProcess = true)`。只承诺退出进程，须从车机桌面重新打开；不承诺自动拉起，不重启车机。进程消失不能代替真实资源释放验证。
- 清理在等待超时后才完成（晚完成）时自动回到空闲首页，不需要用户操作。
- 配置变化、重复点击、后台停止回调、代次失效：状态由宿主持有，不靠一个永不返回的回调；`CarPlayBackgroundSession.stop` 的等待者要么得到结果，要么在阻断状态下被明确结束。

原型：`DiPlayNativeRenderCapture` 的 `prototype*` 用例，展示数据，按钮文案是直接写到现有按钮上的提议文本，尚无字符串资源（六语言在 S8 补）。产物清单见任务目录 `output/UI-GATE1-READY.json`。

### Gate1 v2 修正与后续顺序

新独立审核发现 H1/M1–M3，第一版 Gate1 未通过。v2 采用“检查为主、退出为次”，主卡解释切换/换机限制；诊断使用对应原因、检查与退出的准确语义，并说明返回不开始连接。展示原型扩展两高度、两模式、两 transport、两状态、1.3 字级及诊断 pane。仍不接业务，等待新的独立复验。

根因假设：旧原型把仅退出的动作称为重启、层级与恢复顺序相反，且诊断沿用手机重启建议，因此用户无法预测恢复结果；此次只修展示契约，业务死局保持待修复。

S3b/S5/S6/S7/S9 与原计划同序推进；不复做已验证轮转、模糊等价与 Picnic 排除。Windows 首批构建/审核材料在任务 output，实际数据不代表剩余优化或实车验收。

Gate1 v3：releasing 诊断先说明当前只需返回观察；检查/退出只作为稍后出现“连接已暂停”时的条件操作，避免让用户寻找清理中卡片上不存在的按钮。blocked 动作不变。

## S8 业务接入（Gate1 v3 已通过）

根因假设：清理失败未被作为进程级可观察状态持有，Host三条出口保留关闭门却丢失恢复入口/停止结果；仅Activity字段无法覆盖重建后的首页。

最小责任边界：CarPlayBackgroundSession继续唯一进程级owner与停止门，增加同一pending-close记录（原controller、只读阶段与一次recheck动作、单一当前Host观察者）；失败回调显式Boolean，调用者仅成功才启动/切换。Host负责四秒初始等待、阻断呈现及一次非阻塞确认；确认晚结束后回空闲而不自动连接。退出使用独立有界进程结束路径，不排队在teardownExecutor后，不承诺资源已释放或自动拉起。

正常首页和投屏揭示策略保留；配置变化只重绘同一全局状态，后台/旧代次回调不能开新owner。诊断在模型中带D1上下文，保留打开pane与返回焦点；六语言随字符串资源接入。

## S9 统一预算实施（2026-12-09，Codex SSH）

根因假设：报告和音频直接打开外部文件绕过唯一 Store，且 writer 生命周期未纳入 generation 退出，故逐文件上限不能限制跨 setup/session 的累计增长。

需求：保留全部旧报告/audio，只读动态计费；所有新增 API18 已知报告和音频由当前已就绪 runtime 的同一个 Store 原子预留，默认256MiB、硬3GB、至少512MiB free。未知扫描/空间/只读路径拒绝；非 API18 provider 路径不宣称同样保证。

架构/Change Necessity：Decision: code-change。Store仍是唯一额度 owner；common 外部输出 adapter 不扩大 ownedPaths 删除边界，shared 只消费 java.io provider。最低充分修改是重绑两个直接 writer 到该 owner，移除旧三流占位，新增 runtime diskworker 准入及 teardown 撤销；不能仅改文档或给目录独立 cap。PatchShape=owner adapter；CanonicalOwner=ForensicsRuntime/ForensicsStore；Minimality=sufficient repair。不改变媒体输出、XCAUDIO1格式、packet/maxBytes、marker消费与USB/HUD/热点。

计划：先真实旧入口同名覆盖 RED；随后 adapter/producer/生命周期与小契约ADR；新增真实文件Store反例覆盖预算并发、完整promise、历史累计、关闭失败/代次、同名/UTF8块目录/路径/未知扫描/外部分区；重跑受影响 common/shared 与 lint。独立review由协调者另派，不在此复制实施。Windows负责最终APK构建及OSS，实车指标仍未验收。

## S8独立规格复核后的最小修补（2026-12-09）

根因假设：shutdown的成功出口只处理自身waiters而遗漏同一PendingClose期间的stopWaiters；新Host注册observer时不回放已有PendingClose，故重建后没有接续晚完成轮询。Decision: code-change，仍由原BackgroundSession/Host负责同一关闭门，补完成生产者与状态订阅重放，不增加owner/transport，也不改变Controller最终失败结论。先用真实shutdown+两stop等待者和真实location阻塞关闭+旧Host销毁/新Host生命周期复现，成功/失败/注册前成功/旧续程不复活/后续显式认领作为回归。全量fixture污染按顾问独立证据另修，不改生产clear放宽关闭门。

## S9独立复核P2：音频SETUP不得等待预算worker

根因假设：AirPlay handleSetup逐流调用onAudio，capture构造同步diskOutput.await(2s)在listen/SETUP响应前等待incident worker，故显式marker诊断会拖慢正常媒体。Decision: code-change。shared改小型异步request/onReady，runtime在原worker的32容量队列offer，不开新线程、不缓冲包；未ready包跳过计数，晚ready/close/旧代次以原writer门关闭或保债务。报告继续后台2s有界等待。用真实runtime阻塞worker+latch和真实capture构造证明旧等待RED，修后保证SETUP不等且关闭前后回调恰好一次。删去本slice新增fd.sync，原capture无该物理持久契约，确认buffer及文件close后才释放足够；不增加packet close物理同步开销。

## S8质量复核：公开BLOCKED时的同步重入

根因假设：初次waitfalse把blockClose通知先发出，observer可在UI任务执行前资源已完整成功时同步recheck/completeStop(true)，抢先复活原超时stop续程。先按三条真实Host路径（disconnect/restart/shutdown）、真实location latch、实际onStart observer及暂停UI时序RED；最小修复应在同一PendingClose状态转换内先将原失败批次以false结束，再公开可触发recheck的通知，并守住回调重入仍看到阻断态。不放宽Controller最终结果，不新增owner。

## S9取消清理与启动重放独立复核

根因假设（取消）：报告result已交付、worker在真实Store扫描阻塞期间，32个audio业务请求填满队列；中断caller后其cleanup offer失败被忽略，已登记writer无调用方直到stop。真实临时文件/Store/consumer回调RED为writers=1。Decision: code-change，后台caller直接关闭已交付输出，不把必要关闭放进可拒绝队列；未交付沿abandoned握手在worker关闭，close失败原债务仍可见。

根因假设（StartupRace）：基线RUNNING只表示setUp完成而非front consumer barrier；本轮loop先做请求/状态扫描扩大旧测试立即断言重放的窗口，Windows稳定RED、Mac调度下通过。保留RUNNING语义；loop先消费缓冲事实，setup末首次budget sample后下一采样延后5秒；测试等待实际earlySignalsReplayed条件，原bundle/probe/丢失内容断言全部保留。此项独立commit，不引入固定sleep或放宽断言。

## Windows回调吞吐差异的最后小切片

根因假设：满队列取消回归在Windows5秒内尚未处理完32个真实audio准入，额外逐request状态全扫增加工作量；不是取消close/死锁的证据。协调者三份有效jcmd栈在1.57/3.29/4.96秒持续RUNNABLE，均位于FileSafety/Store.reserve/producerPromise/strictSize文件系统扫描，未采到refresh，不能把它定为唯一根因或宣称改善比例。最小处理：去掉audio每request finally重复状态采样，保留Store reserve和外部分区floor全部检查、依现有5秒周期状态sample；32callbacks测试无产品5秒吞吐SLA，改项目既有15秒有界consumer等待并记录失败剩余count，仍断言32全部完成及writer0。SETUP构造500ms不等待门不放宽。Decision: code-change，限此一处冗余采样与对应测试时限/诊断。

## 43最终全量后的测试隔离小切片

根因假设：HostRevealReevaluationTest换手机走真实shutdown后，旧After先销毁/clear再关闭Controller，没有等待Host teardown与主线程成功release，故PendingClose在fixture后残留并污染同SDK后类。只改该测试及本10/20/90，不动43冻结产品。先在现有真实换手机用例注入成熟PausedExecutorService控制Host cleanup，在旧After增加PendingClose/isStopping后置断言取得确定RED；再真实drain/await Controller、Host worker及main release后才clear/销毁，保留原全部业务断言及有效回归。不延长2秒求绿、不强制null全局字段、不改production clear/store、不fork隔离。

## 52 续接：审查问题修复与实测驱动的音画优化（2026-12-09，原生 Mac Fable）

### 需求与边界

- 授权：修改本 App 必要源码、有效回归测试、既有文档和 52 构建 recipe，在本分支分切片本地提交。不 push、不上传、不建 PR、不合 main；不连接/安装/重启/操控车机，不切热点/USB/导航音量/HUD/4G；不装新工具或依赖。唯一产品与 Git 写入者是本会话。
- 不变量：3,000,000,000B 硬上限、默认 256MiB、512MiB 空间底线；未知外部历史不当 0；关闭未确认保留债务与代次；旧报告/音频/日志不删不改；API18、单 DEX035、同签名、78 asset/native 保护、永久 5GHz 维护、USB guard、HUD、导航/音乐独立音量、焦点语义、AAC 质量、USB/NCM 配置。
- 证据口径：Windows 全量 1512 项零失败/46 跳过是协调者提供的证据。Mac 上 shared 两项 `dalvik_cache_alias` 路径别名失败原样保留，不写成零失败。主机测试不等于实车改善。

### 上一轮审查逐项处置

| 项 | 处置 | 依据与计划 |
|---|---|---|
| P1-1 外部扫描未知使 runtime 退出 | **确认缺陷**（已经真实 `setUp` 接线复现） | 见下文 A1。复现还暴露两处同源问题：未挂载的空挂载点被当成 0 历史；存储在运行中失效时，已预留的事件包因一个仅供说明的元数据字段抛错而无法提交。 |
| P2-1 报告失败原因不可见 | **确认缺陷**（实现缺口）；多条件准入本身是 S9 的既定设计 | A2：在错误属主保留类型化原因，Host 与设置页两个入口给出可行动的六语言提示，原异常照常记录。Host 自检失败时 runtime 未启动这一条在 A2 核对后单独给结论。 |
| P2-2 每 5 秒全量扫描 | **待测假设** | A3：先在主机量化真实扫描调用数与文件系统操作数，再改为按需/低频；reserve 与 target floor 的新鲜检查不动，状态旧值不参与配额判定。 |
| P3-1 RELEASING 期间 Host 重建后不重绘 | **待测假设** | A4：能稳定复现才修；最终 false 门、旧失败续程不复活、明确新连接才有新 owner 三条保持。 |
| P3-2 音频 capture close 等扫描锁 | **待测假设** | A5：沿真实 `media.onAudio` 的重复 SETUP/TEARDOWN/512 包上限复现后修；不新增无界队列、每包扫描或常驻线程。 |
| P3-3 flush 失败不关底层流 | **确认缺陷**（静态成立，A5 取运行证据） | A5：flush 失败后仍关闭底层流；关闭未确认继续保留债务与旧代，不提前 release。 |
| P3-4 pendingClose 期间 intent 丢弃 | **倾向既有设计限制**，A6 核对契约后定 | 既有契约是“取消、返回及重复启动请求不自动重连”，重放 USB intent 可能复活旧失败连接或抢旧 owner；没有充分证据不扩大连接状态机。 |
| P3-5 测试覆盖缺口 | **确认** | 随各切片补：A1 补真实 `setUp` 接线与真实 `saveLegacy` 入口；其余随 A2–A5。 |

### A1 架构结论与 Change Necessity

- 属主：预算输入是否“已知”由扫描属主 `LegacyProducers` 判定；何时开始磁盘侧工作由 `ForensicsRuntime.setUp`（worker 线程）决定；额度仍只有 `ForensicsStore` 一个 owner。Host 入口不变，仍只调用一次 `startForensics`。
- 根因假设：`setUp` 把“外部历史暂时不可知”当成不可恢复的初始化错误，并且在知道预算输入之前就已开始磁盘侧工作，所以一次未知既让整代退出，又没有任何重试者。
- Decision: `code-change`。不改代码时，开机自启早于挂载、根目录不可读或 ROM 把根做成链接，都会让整段行程没有取证和手动报告。只加 `try/catch` 让 runtime 继续则会在未知历史下放行内部写入，违反 3GB 上限，不采用。
- 最小边界：
  1. `setUp` 最前面增加“等预算输入已知”一步：`Environment` 状态为已挂载（或只读挂载）且全部 producer 严格扫描成功之前，本代只保留内存前端（hub、watchdog、有界事实队列），状态为 `WAITING_STORAGE:<原因>`，不建 Store 目录、不恢复债务、不建应急日志/黑匣子、不起 helper、抓包和心跳。之后退避重试（1 秒起、上限 15 秒）。通过后把原有 `setUp` 执行一次。因为等待期间没有启动任何磁盘侧部件，重试不存在“旧 helper/writer/心跳未收尾”的问题，测试用计数后端和线程名证明。
  2. 未挂载判定进入 `legacy_reports` 扫描本身，运行中卸载（挂载点变成可读空目录）同样是 `SCAN_UNKNOWN`，所有 reserve 继续由 Store 拒绝。
  3. 只把 `Environment` 报告的根解析为规范路径（平台自己的别名，如 `/sdcard`），根以下的任何链接照旧拒绝；`saveLegacy` 的目的地核对按同一规范路径比较。外部应用目录下的音频目录不做别名处理，别名 ROM 上仍按原逻辑拒绝。
  4. 仅供说明的字段（能力报告、事件元数据、债务日志行）遇到未知扫描时写出 `SCAN_UNKNOWN` 文本或 -1，不再中断 `setUp` 或事件包提交；准入判定不读这些字段。
- 保留的行为：未知时拒绝一切新增；运行中失效不退出本代，恢复后自动继续；等待期间报告与音频准入拒绝；`stop()` 可随时取消等待并交接下一代。
- 已知限制：等待期间事实只在内存，队列 4096 满后计数丢弃；通过门之后到 `RUNNING` 之间若再次失效，应急日志/黑匣子/抓包按既有“启动时被拒”路径显示 SKIPPED，本代不再重试这些部件（与既有空间不足启动一致）。`getExternalFilesDir` 在已挂载时返回 null 或抛错的情况，A1 提交时沿用了原来的仅内部 producer 行为；独立审查指出这等于把外部应用目录的历史当 0，结论成立，已在下文 A1b 改为等待。
- 验证：`ForensicsStorageWiringTest`（真实 `start`→`setUp`、`Environment`/`StatFs` shadow、真实 `saveLegacy`），先 RED 后 GREEN；邻近 `ForensicsRuntimeGenerationTest`、`StartupRaceTest`、`RuntimeDebtOrderTest`、`GeelyForensicsBackendsTest`、`ExternalDiagnosticOutputsTest`、`LegacyProducerBudgetTest`、`ForensicsStoreTest`、`DiagnosticExportStoreTest`、`IncidentRecorderTest`。Robolectric 默认外部存储状态是 `removed`，启动真实 runtime 的既有夹具需要显式声明已挂载，这是前提声明，不是放宽断言。

### A1b：已挂载但应用外部目录不可知（A1 独立审查的条件性 P1）

- 审查结论我同意，代码证据一致：`awaitKnownStorage` 用 `runCatching{getExternalFilesDir(null)}.getOrNull()` 把“平台答不出”与“没有外部目录”合并成 null，`LegacyProducers.of(files, null, …)` 于是只列内部目录，外部 `audio-captures`、`frame-trace` 的既有历史不进预算；这一代之后 `AndroidMediaSink` 重新取到外部目录时还会往未被列为活动路径的目录写 frame-trace。51 基线已有此行为，A1 没有引入但也没有覆盖。
- 根因假设：存储门只验证了共享根，把应用外部目录这个预算输入的“未知”当成了“不存在”。
- Decision: `code-change`。最小边界只在 `awaitKnownStorage`：已挂载状态下 `getExternalFilesDir(null)` 抛错或返回 null 时抛出具名 `SCAN_UNKNOWN:external_files_dir:<异常类名|unavailable>`，走已有的等待与退避；拿到平台给出的真实路径、并且全部 producer 严格扫描通过后才固定本代 Store。不猜路径、不把未知计 0、不另开内部预算。`KnownStorage.external` 因此不再可空，音频目录白名单固定包含外部目录。
- 与生产 writer 的路径一致性：Host 的一次性音频抓取目录和 `AndroidMediaSink` 的 frame-trace 目录都直接用 `getExternalFilesDir(null)` 的返回值，Store 的 producer 与音频白名单用的是同一个平台返回值（不做 canonical 改写），两边指向同一路径。扫描只拒绝叶子本身是链接的情况，平台在祖先上的别名不影响扫描；音频写入的 `requireSafeAncestors` 对祖先别名仍会拒绝，这是 A1 已列的既有限制，结果是拒写而不是漏计。
- A1b 提交时把“启动后平台又答不出外部目录、`AndroidMediaSink` 退到内部 `frame-trace`”记成了保留的既有设计。复审（P1-FALLBACK）指出这是硬预算缺口而不是可以只记录的限制，结论成立，已在下文 A1c 修复；这里的原判断作废。
- 行为差异（需实车事实）：API18 的 `getExternalFilesDir` 在目录不存在且创建失败时返回 null。如果 H53 上该调用在已挂载时长期返回 null，52 会一直停在 `WAITING_STORAGE:SCAN_UNKNOWN:external_files_dir:unavailable`，而 51 会以仅内部预算运行。应用声明了 `WRITE_EXTERNAL_STORAGE`，Host 现有的一次性外部抓取标记也依赖该目录可用，但本轮没有 H53 的直接读数。

### A1c：frame-trace 备用目录的未来增长没有预留（复审 P1-FALLBACK）

- 来源：任务目录 `inputs/NATIVE-REPAIR-A1B-REVIEW.md`。我同意：`LegacyProducers` 给外部 `frame-trace` 计 `max(actual, 64MiB+块开销)`，给内部 `files/frame-trace` 只计实际大小；而帧日志的写入者每建一个 decoder 都重新选目录，只按所选目录自己的 64MiB 规则放行，不经过 Store。外部目录已满时 Store 会把剩余额度承诺给别的诊断，之后写入者改写内部目录，总量就超过承诺；配置到 3,000,000,000B 时会越过硬上限。
- 根因假设：预算只给“启动时认定的活动目录”预留了帧日志的未来增长，而写入者实际可写的是两个目录。
- Decision: `code-change`。最小边界只在 `LegacyProducers.of`：帧日志可运行（阶段 B 且诊断开启）时，外部与内部两个 `frame-trace` 目录各自计 `max(actual, 64MiB + 9 个块)`；两个名字指向同一物理目录（没有外部目录，或外部目录就是 files）时只算一个；帧日志不可运行时两个目录都只计实际大小。写入者、Store、属主、3GB/256MiB/512MiB 三个数值都不动，不删旧文件。
- 代价：默认 256MiB 额度下，阶段 B 加诊断的构建现在为帧日志预留约 128MiB（原来 64MiB），日志约 9MiB，留给抓包环、事件包和报告的额度相应减少约 64MiB。这是保证上限所必须的；需要更多事件留存时可以调高配置额度（上限仍是 3,000,000,000B）。
- 既有断言的变更：`LegacyProducerBudgetTest.frameTraceAndAudioCaptureBoundsFollowTheirProducers` 里“备用目录只按实际大小计”的断言记录的正是被判定为缺口的行为，改为断言备用目录带同样的上界，并补一条“关闭时两个目录都不预留”。其余断言未动。
- 顺带处理 A3 独立审查的 P3 排版项：`ForensicsStore` 新增的两个计数器声明拆成一项一行。

### A1d：去重不能吞掉被链接的帧日志目录（A1c 复审的新 P2）

来源：任务目录 `inputs/NATIVE-REPAIR-A1C-REVIEW.md`。我同意：A1c 里 `sameDirectory` 直接比较两个 `frame-trace` 候选的 canonical 路径，`files/frame-trace` 若是指向正常 `external/frame-trace` 的符号链接，两者 canonical 相同，备用 producer 被去掉，原来会拒绝这个链接的严格扫描就不再执行。这是我在 A1c 引入的回归。它不等于证明物理占用会越过 3,000,000,000B（目标目录没变，只被计一次），问题在于“producer 子目录是链接就拒绝”这条既有契约被绕开了。

- 根因假设：去重看的是解析后的最终目标，没有先看候选目录自身是不是链接。
- Decision: `code-change`，只改 `sameDirectory`：任一候选自身是符号链接就不合并，两个 producer 都保留，由既有的 `strictSize` 拒绝；其余情况照旧按 canonical 比较，所以同一路径、经 `.`、经平台根别名到达的同一目录仍然只计一次。两个独立目录各自的完整上界、关闭时只计实际、单一 Store 都没有动。

### A2：报告保存失败的原因（P2-1）

- 根因假设：拒绝发生在预算属主（`saveLegacy`、`ForensicsRuntime.diskOutput`、`ExternalDiagnosticOutputs.open`），但它们只抛带内部代码的 `IOException`；两个入口拿不到“是哪一类失败”，Host 只能显示异常类名，设置页对所有原因都显示同一句“根目录不可用或不可写”。
- Decision: `code-change`。最小边界：
  1. 属主在抛出处给出类别：`DiagnosticSaveException(failure, detail)`，是 `IOException` 的子类，原有调用方和音频路径不受影响，`detail` 保持原文供日志使用。类别七种：存储未就绪、空间不足、诊断数据达到上限、诊断正在记录（worker 占用/队列满/2 秒无应答）、正在启动或停止、诊断存储未运行、其他。入口不解析消息文本。
  2. runtime 用自己的两个状态位（正在等存储、setup 失败）给出“未就绪”的类别，不从状态字符串反推。
  3. 两个入口：标题沿用已有的“无法保存报告”，正文是原因加下一步，共七句、六种语言；Host 仍是一个“确定”按钮，设置页仍是“重试/关闭”。设置页 API19 以上的选择位置与 Downloads 路径不经过预算属主，保持原有提示。原异常连同类别写入 logcat，Host 另写一行到会话日志文件（经既有脱敏）。
  4. 原来只有中英文的“重试”按钮补齐另外四种语言；被替换掉、不再引用的 `legacy_report_failed` 删除。
- Host 自检失败时 runtime 未启动（审查在 P2-1 里单列的一条）：结论是**保留为既有设计限制，但给出明确原因**。报告必须经唯一预算属主写入是 S9 的既定设计；让设置页自己启动取证 runtime 会在 Host 从未运行的进程里拉起特权抓包和 helper，并且没有对应的停止者（现在由 Host 结束时停止），这是新的生命周期，本轮没有证据支持扩大。现在该场景显示“诊断存储未运行。请打开 CarPlay 主界面或重启 DiPlay 后重试。”自检失败本身仍由设置页原有的认证错误界面说明。
- “诊断数据达到上限”的提示建议移走较早的 DiPlay 诊断报告：报告是用户可见且计入预算的部分。若额度是被应用内部的事件包或日志占满，这条建议不一定足够，属于已知局限。
- UI 规则：已读任务目录 `rules/APPLE-UI-WORKFLOW.md`、`rules/ui/impeccable/reference/craft-floor.md`、`harden.md`，以及 `rules/ui/apple-design/references/hig/alerts.md`、`feedback.md`。Impeccable 的上下文加载器是 Windows 入口，Mac 上没有运行。本片只改系统对话框里的文字，没有新布局、颜色或控件。Gate 1 为实现者自审（文字与代码层面）：标题说明情况、正文给出原因与恢复办法、不含内部代码或异常名、按钮未改；长译文由系统对话框自动换行，阿拉伯语方向由系统对话框处理。独立设计审核未执行。Gate 2（真实渲染、六语言实际换行与 RTL 观感）待验证，需要车机或模拟器截图。

### A2b：A2 独立审查的三项 P2

来源：任务目录 `inputs/NATIVE-REPAIR-A2-INDEPENDENT-REVIEW.md`。三项我都同意，代码证据一致。

1. **读不到剩余空间被说成“空间不足”。** `ForensicsStore.check` 对 `available < 0`（生产读取者把读取失败变成 -1）返回 `LOW_SPACE`，目标卷第二次读取同样合并；A2 把它映射成了“请清理空间”。修法在属主：拒绝结果带一个类型化标记 `freeSpaceUnknown`，`ExternalDiagnosticOutputs` 对内部卷与目标卷两条路径都把“读不到”归为“存储未就绪”，已知不足仍是“空间不足”。照样拒写，512MiB 底线与统一预算不变；Store 自己记录的 `LOW_SPACE:free_space_unknown` 文本不变，界面不解析它。
2. **“繁忙”被写成“正在记录故障”。** 该类别只表示磁盘 worker 两秒内没有应答或队列已满，它在忙什么这里并不知道（A2 自己的用例就是用一个慢的音频输出占住 worker）。六种语言改为“诊断任务正忙，请稍后重试”一类，枚举与源码注释同步改正。
3. **页面销毁后失败的原异常没有记录。** A2 把记录放在了弱引用与页面销毁判断之后。现在两个入口都在后台线程里、拿到结果之后立刻记录原异常（含类别与完整异常对象），之后才做页面生命周期判断；销毁判断仍然只决定是否弹对话框。Host 的会话日志行改用启动保存时取得的日志引用，不依赖页面还在。不为了记录而启动 Host、runtime 或连接。

### A4：普通断开期间重建的 Host 不重绘（P3-1）

可稳定复现（见 90-evidence A4），同意审查结论：门本身已经正确释放，只是新 Host 的画面没有跟上。

- 根因假设：`refreshTeardownHome` 在“已无 pendingClose”时只处理曾经被阻塞过的关闭；替换 Host 观察到的是别的 Host 发起的普通关闭，旧 Host 的收尾只重绘它自己。
- 第一次尝试无效并已改掉：在收到“关闭完成”的通知时立即重绘。这个通知先于同一批 stop 的结束发出，此时门仍报告“正在停止”，首页被算成“正在连接”，替换 Host 从一张错误的卡换到另一张。
- Decision: `code-change`，两处：
  - 门在一批 stop **干净**结束之后再通知一次观察者。失败的批次仍由 `blockClose` 按它原有的顺序发布，这里不加任何东西；通知只触发观察者的只读刷新，不改变门的任何状态。
  - `refreshTeardownHome` 增加一个分支：观察到的关闭不属于本 Host、已干净完成、且门不再处于停止中时，清掉观察并重绘。用户请求的断开之后回到空闲首页，与旧 Host 本来要显示的一致；不是用户请求的关闭（旧 Host 自己的重连）只重绘，不改任何状态，旧 Host 的续程照旧归它自己。
- 保持不变：只有完整成功才释放；最终 false 仍停在阻塞页；旧的失败续程不复活；替换 Host 不因为重绘而连接，只有明确的新连接才产生新 owner。发起关闭的 Host 自己不走这个分支。

### A6：pendingClose 期间的连接请求被丢弃（P3-4）——保留为设计限制

结论：不改。关闭未完成期间到达的连接请求（USB 插入、传输切换、开机自动连接标记）被丢弃，关闭完成后也不重放。理由：

- 关闭完成之前旧 owner 可能仍持有 USB 或无线通道，这期间不能开新的 owner；这是 D1 关闭门失败即停的前提。
- 完成后重放等于在用户刚断开之后自动连接。既有规则是取消、断开、返回首页和重复的启动请求都不自动重连；一个落在断开窗口里的插入事件无法与“用户想重新连接”区分。
- 落在普通重连窗口里的请求若被重放，会在旧 Host 自己的重连进行中切换传输方式，与“忙态禁止切换 transport”冲突。

A4 之后这条限制对用户的代价变小了：关闭完成后无论是原 Host 还是替换 Host 都显示可操作的空闲首页，用户点连接或重新插拔即可。新增一个刻画用例固定这条契约（断开窗口内的 USB 插入：Host 不被替换，已保存的传输选择不变，关闭完成后停在空闲首页，不出现新的控制器或会话）。

一处未改的既有行为，如实记录：USB 插入以**新实例**启动 Host 时，`onCreate` 在门判断之前就把传输方式保存为 USB。它不会开始连接，只影响之后首页显示和下次连接用的传输方式；这是所有状态下都有的行为，不是关闭窗口特有的，本轮没有证据说明应当改它。

### A5：音频 capture 的关闭路径（P3-2、P3-3）

两项我都同意，并且沿真实链路复现了。

- **P3-2 根因假设：** `ExternalDiagnosticOutputs.Writer.close()` 要拿 `admission` 监视器并在其中向 Store 归还预留，而磁盘 worker 在一次准入里从头到尾持有 `admission`，Store 在整个预算扫描期间持有自己的锁；所以音频接收线程（第 512 包触发关闭）和控制线程（重复 SETUP、TEARDOWN、会话结束）会等一整次扫描。
- **P3-3 根因假设：** 最后一次 flush 失败后没有人去关底层文件。实测有两层：`AudioPacketCapture.close()` 在 flush 抛错后直接放弃、不再调用 close；`Writer.close()` 自己的 flush 抛错后也跳过了 close。描述符要到 runtime 停止才可能被释放。
- Decision: `code-change`。最小边界只在这条关闭路径上：
  - 登记表（写入者集合、计数、已关闭待归还的预留）改用一把只做内存操作的小锁；`close()` 只做自己文件的 flush 与关闭，然后在小锁下把预留移入“已关闭待归还”，不再碰 `admission`，也不调用 Store。
  - 归还预留由磁盘 worker 做：每个 tick 一次、每次准入开头一次、撤销时一次；没有待归还项时只是一次 volatile 读取。不新增线程，不按包扫描；待归还列表最多与已准入的写入者一样多，而每个写入者都是经 Store 预留准入的，所以有界。
  - 归还之前，该预留在 Store 里照常计费，目标分区底线的扣除里同时计入“未关闭”与“已关闭待归还”两部分，只会偏保守。3,000,000,000B 上限、256MiB 默认额度、512MiB 底线、Store 是唯一预算属主这几条都没有改。
  - flush 失败后仍关闭底层文件（两层各补一处，且只关一次）；这次关闭仍算“未确认”：写入者留在登记表、预留不归还、撤销返回 false、当前代不交接，与原设计一致。
- 行为差异：正常关闭后，状态文本里的 `promised` 与 Store 的计费要到 worker 下一个 tick（250ms 内）才下降，之前是关闭时立即下降。这段时间里新的准入会先归还再计算，所以不会因此被多拒。
- 不改：capture 的 512 包与 16MiB 上限、文件格式、准入规则、不删除任何历史文件。

### A5b：停止前最后的故障被已关闭采集的旧承诺挡住（A5 独立审查 P2）

来源：任务目录 `inputs/NATIVE-REPAIR-A5-INDEPENDENT-REVIEW.md`。我同意，这是 A5 把归还预留挪到磁盘 worker 之后新出现的顺序差异，已稳定复现。

- 根因假设：worker 的正常循环在每轮 tick 之前归还已关闭文件的预留，但停止分支没有这一步；停止落在下一轮之前时，最后的事实和 `recorder.shutdown` 在这些预留仍然计费的状态下申请事件包。
- Decision: `code-change`，一行：worker 退出循环后、转发最后的事实和 `recorder.shutdown` 之前，调用一次 `externalOutputs.releaseClosed()`。它只归还“文件已 flush、已关闭并得到确认”的预留；仍在写的和关闭未确认的写入者不在那个列表里，照旧持有全部承诺，到 `revokeAll` 才处理，关闭失败的继续挡住代次交接。Store 的额度、底线、owner 门都没有改；空间确实不够时最后的故障仍然被拒绝并留下 `SKIPPED_NO_SPACE` 记录。
- 顺带按审查的 P3 建议收紧了 A5 真实链路用例的收尾：发送端 socket 登记后在 `@After` 统一关闭（断言中途失败时也会关），控制线程池限时等待结束。

### A3：周期预算扫描（P2-2）

- 先测量（见 90-evidence A3）：空闲的运行中 runtime 在 11.5 秒内做了 2 次状态采样，共 4 遍 producer 全量扫描和 2 次取证根目录递归扫描；一次采样在主机的代表性目录上约 35ms 且几乎全是 CPU 时间。静态核对另外确认：采样结果 `budgetState` 只被 `ForensicsRuntime.capabilities()` 读取，而生产代码里没有任何地方调用它（事件包里的能力信息来自另一份启动时生成的报告），所以这项周期工作在车上没有读者。
- 根因假设：状态文本被做成了定时刷新，而它的读者是按需的。
- Decision: `code-change`。最小边界：去掉 worker 循环里的 5 秒定时采样；状态改为按需——启动完成时一次、每次报告准入之后一次（原有行为）、以及 `capabilities()` 被读取且上次采样超过 1 秒时向 worker 提出一次采样请求（读取方线程不做扫描，本次返回上一次的值和它的年龄）。`reserve`、`checkOutsideBudget`、目标分区底线检查一行未动，仍然每次自己扫描；状态文本从不参与配额判定。
- 为了能在车上和测试里数清扫描次数，`ForensicsStore` 增加两个只增计数器（producer 全量扫描遍数、根目录扫描次数），不参与任何判定。
- 试过又撤回的一处：把“报告准入后的状态采样”挪到答复调用方之后，可以让报告少等一次全量扫描，但它改变了已审查过的交付顺序，使 `interruptedDeliveredReportClosesEvenWhenBusinessRequestQueueIsFull` 赖以复现的时序消失（该用例因此失败）。这不在 P2-2 范围内，已恢复原顺序，用例未改。

### 切片 B：声音晚于画面与画面流畅度（用户已确认方向：声音比画面晚）

证据来源只有三类，互相不混用：51 的两段实车日志（按 `window.json`、`motion-map.json` 的起止时间裁切，分析时去重，原始日志不动）、独立证据复核、源码调用链。口型偏差的大小没有物理测量；下面每一项都分开写“代码事实”“主机上证明了什么”“车上还要验证什么”。

#### B1：告诉手机的“正在播放的采样”是混音器取走的位置，不是已经出声的位置

- 代码事实（51）：无线 AAC 音乐流每约 2 秒回答一次手机的 feedback，其中 `sampleTime` 取自 `AudioTrack.getPlaybackHeadPosition()` 映射回的 RTP 位置；设备信息里各音频类型的 `outputLatencyMicros` 全部声明为 0。播放头数的是混音器从轨道缓冲里取走的帧，取走之后还要经过混音、HAL 和功放才出声。也就是说，接收端从两处都告诉手机“取走即出声”。
- 根因假设：手机按这个回答把画面对到声音上，而声音实际比回答的位置晚一段输出通路的时间，所以听起来声音在画面之后。方向与用户的反馈一致；这段时间在 H53 上有多长没有测量，所以它是不是唯一原因、占多大比例都不知道。
- Decision: `code-change`，范围只在无线 AAC 音乐流的 feedback：
  - 报告的位置改为“已出声的位置”= 播放头 − 平台自己报告的轨道以下输出延迟。这个数字逐轨读取：API 18 上隐藏的 `AudioTrack.getLatency()` 是“输出延迟 + 轨道缓冲时长”，减去实测的轨道容量（H53 上是 24,960 帧，520ms）就是轨道以下的部分。这是 API 19 之前计算可听位置的通行做法，用的是设备自报的数字，不是调出来的常数。
  - 设备不报、报的不超过缓冲、或超过 500ms 的读数一律按 0 处理并在诊断里写明原因；这时行为与 51 完全相同。位置只前进不后退。RTP 断点要等“听到”它时才跨过去。
  - 不改的东西：300ms 起播、轨道容量、重缓冲判定、AAC 质量、音量与焦点路由、视频路径；没有给视频加任何延迟；`outputLatencyMicros` 的声明仍是 0（只在 feedback 一处修正，避免手机把同一段延迟算两次）；USB 和其他音频流不走这个时钟，行为不变。
  - 诊断：`feedback_timing` 行末尾增加 `outputLatencyFrames` 与来源说明，`track_plan` 行同样带上；原有字段含义不变，`playbackHeadFrames` 仍是原始播放头。车上读这一行就知道 H53 自报的输出延迟是多少、有没有被采用。
  - 对照开关：应用内部或外部 files 目录下放一个 `audio-raw-head-feedback.enabled` 文件，下一次连接起就按 51 的方式报告原始播放头；文件不会被消费，删掉后恢复。它只为同一个包在车上做前后对照。
- 已知不能由此解决的部分：平台报告的数字不包含车上外置功放或 DSP 自己的延迟；H53 如果报 0，这项改动没有任何效果，声音晚的原因要另找。

#### B1b：播放头停住之后的尾音，和内部重建过的音轨（B1 独立审查两项 P2）

- 审查结论（`inputs/b1-independent-review-20261209-bae46179a0d4`）：正常连续播放时 B1 的算法有 Android 4.3 源码依据；两处不完整。两处都先在未改动的渲染器上复现，再改。
- P2-1 根因：B1 的时钟只做“播放头减延迟”，没有时间。缓冲耗尽后渲染器暂停音轨，播放头停在已写末端，混音器已经取走的最后一段还在往外放，但报告的位置永远停在末端之前一个延迟；恢复后新数据推着播放头走，报告的位置又把早已放完的旧尾段再走一遍。
- Decision: `code-change`。时钟记下每个播放头读数第一次被看到的时刻。播放头在走时结果与 B1 相同；播放头停住时，已经取走的部分按经过的时间继续计为出声，一个延迟之后到达末端并停在那里，永远不超过播放头。渲染器在暂停音轨的那一刻多告诉时钟一次，这样即使停顿期间没有任何 feedback，停顿的起点也是准的。延迟为 0（对照开关或平台不报）时时间不起任何作用，与 51 相同。
  - 这依赖一个假设：播放头停住之后输出通路还在继续放。设备自己也停了的话，报告会偏早，上限是一个延迟。
- P2-2 根因：轨道容量只在建轨时量了一次，总延迟却每次 feedback 重读。系统可以在同一个 `AudioTrack` 对象下重建底层轨道并把缓冲变大，总延迟随之变大，用旧容量去减就把多出来的缓冲当成了输出通路（审查的例子：实际 100 毫秒被算成 380 毫秒，还在 500 毫秒的可信范围内）。
- Decision: `code-change`。每次读总延迟时在它前后各读一次当前容量，两次一致才采用；不一致再试一次，仍不一致本次按 0 处理并写明 `buffer_changing`。容量读不到沿用已有的 `buffer_unknown`。
- 没有改的：延迟的取舍规则和 500 毫秒上限、起播与缓冲、音量与路由、视频。

#### B2：同一轮取出的两张已解码画面只提交最新的一张

- 代码事实（51）：B 阶段的解码线程每一轮无阻塞地把解码器已经出好的画面取完，只把最后一张交给 Surface，其余的不渲染直接退回（`VideoOutputBatch`，计数为 `superseded`）。这是 10 月 28 日加的策略，当时的假设是逐张提交会让显示一直在追旧画面，该假设的实车收益当时就写明没有证明。
- 实车计数（四个窗口，都是 51）：早间两段是 17/168、19/189；晚间两段是 159/1546、52/622。四段都在一成上下，接收帧率与提交帧率之差基本就是这一项。晚间两段用户确认是在听歌、画面基本不动，所以这个比例不是只在大幅运动时才出现。排队和等输入的时间都只有几毫秒，解码驻留约 50 到 80 毫秒，证据不支持去改输入侧。
- 根因假设：被退回的那张通常只比最新的一张早一帧，是因为两帧挨着到达或挨着解完才落在同一轮里；它并不旧，直接退回等于把这一步动画跳过去。
- Decision: `code-change`，范围只在主屏解码器的输出选择：
  - 一轮里除了最新的一张，再保留紧挨着它的前一张。这一轮结束时，如果估计显示队列是空的，就先提交前一张、再提交最新的一张；否则照旧只提交最新的。更早的仍然不渲染退回，所以一轮最多提交两张。
  - “显示队列是空的”用一个上界估计：假设显示每次刷新按提交顺序取走一张，每提交一张，队列清空的时刻就往后推一个刷新周期。只有当前时间已经过了这个时刻才放行前一张。这样最新一张最多比单独提交时晚一个刷新周期被取走（H53 的显示周期读到是 17.5 毫秒）；画面来得比显示快的时候估计值一直在前面，行为与 51 完全相同，追帧的速度不变。
  - 刷新周期从系统的默认显示读取，读不到或不在 30 到 120Hz 之间就关闭这项策略。前一张如果已经超过管线自己的 250 毫秒陈旧界限也不提交。没有引入新的调出来的常数，没有给视频加固定延迟，没有任何等待或定时器。
  - 不改的东西：编码帧一张不丢，参考链、关键帧恢复、每个输出索引只释放一次、释放失败后交给解码器拆除、关闭时不渲染，这些都保持；HUD 和镜像输出的解码器不启用，行为不变；音频、音量、5GHz、USB 都没有碰。
  - 诊断：`pipeline` 行末尾增加 `paced=`（实际多提交给 Surface 的前一张的数量；策略放行但被恢复边界、Surface 或关闭拒绝的不算，计入 `superseded`）和 `pacePeriodUs=`（采用的刷新周期，0 表示关闭）；原有字段的含义和位置不变。第一版在策略放行时就计数，独立审查指出后改为按实际释放结果计（见 90-evidence B2b）。
  - 对照开关：应用内部或外部 files 目录下放一个 `video-newest-output-only.enabled` 文件，下一次连接起主屏按 51 的方式只提交最新一张；文件不被消费。
- 已知的限制：这是对显示队列的估计，不是读数。API 18 没有带时间的释放接口，也读不到队列深度。H53 的合成器如果对这个 Surface 是“只留最新”的模式，多提交的那张在被看到之前就会被替换，这项改动就没有可见效果，也没有额外延迟。它是否让画面看起来更顺、触控是否能感觉到那最多一个周期，只能在车上对照。

#### B 中查过、没有改的：接收路径的每帧分配

- 51 的日志里应用进程大约每 1.7 到 2 秒一次并发 GC，每次回收约 5.5MB。逐条读了接收路径：音频接收循环和帧日志已经复用缓冲；视频接收每帧新建密文和明文两个数组，按早间窗口约 5,970kbps 的码率算是每秒约 1.5MB，大约是回收量的一半。
- 这两个数组去不掉：解密的本地方法按整个数组收发，复用缓冲需要改 JNI 和本地库，而本地库属于不得改动的受保护内容。另一半回收量在日志里没有来源，需要在设备上做分配跟踪才能归因，主机上做不了。
- Decision: `document`。不为了让 GC 数字好看去改没有归因的路径。

### 切片顺序

A1 取证存储就绪门（本节）→ A2 报告失败原因 → A3 周期扫描测量与收敛 → A5 音频 capture 关闭路径 → A4 重建重绘 → A6 intent 契约结论 → B 音画（Windows 51 基线到达后按证据定；到达前审计接收→解码→提交→纹理与音频到包→解码→AudioTrack 调用链并建立主机最小复现）。每片单独提交并在 20/90 记录。A1 提交后输出 `SLICE-A-READY.json` 供协调者独立审查。
