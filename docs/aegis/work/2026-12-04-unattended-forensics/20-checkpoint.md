# 无人值守偶发断联取证（唯一续接记录）

任务：在车机 DiPlay 内实现本地无人值守取证，下一次无线 CarPlay 偶发断联时不再因缺少证据无法排查。
本文件是本任务**唯一**的计划与续接记录；task 目录 `/Users/zyx/work/geely-forensics-development-20261204/`
只放任务外脚本、状态 JSON（`DEVELOPMENT-STATUS.json`）与审查材料，不另建计划。

- 原执行环境：海外 Mac，账号 zyx；Git 唯一变更 owner。
- 分支：`feat/unattended-forensics-20261204`，起点 `d5d3c4c9`（与 origin/main 相同，fetch 已确认无漂移）。
- 授权：2026-12-04 用户“让Mac开始开发……提交代码并推送仓库”，以及 AUTHORIZATION.txt 的硬约束。
  本轮**禁止**接触车辆、安装、采集；推送须经父会话独立审查门；不推 main/upstream，不 force，不建 PR/Issue。
- 批准方案：`/Users/zyx/work/carplay-disconnect-20261204/UNATTENDED-CAPTURE-PLAN.md`（修订版）。
  其中 3G/总预算/原日志保留/抓包报头/跨进程 FD 的描述，以 AUTHORIZATION.txt 的修正为准。

## 1. 需求与验收（来自用户与 AUTHORIZATION.txt）

**必须做**
1. 控制通道各阶段的真实入口/出口与等待状态：read、解密/解析（含半帧等待）、handler、write/flush，记录于
   `AirPlaySession` 控制线程本身。`feedback_timing` **不**作为 handler 入口。
2. 独立看门狗：不与控制线程或 UI 共享阻塞锁；在 EOF 之前，基于控制进度超时与各阶段耗时触发。
   需兼顾 RTT/0 窗口异常、半帧、EOF、首次重连失败、蓝牙恢复后的接收间隙。触发只做读取，不改变业务。
3. 冻结故障前后窗口（含首次重连），形成原子故障包，并能从重启遗留中恢复；Mac/Windows/外网离线时照常工作。
4. 受约束的固定 uid0 helper：只读的内核/系统证据（线程内核栈、dmesg、系统 logcat、dumpsys wifi、/proc/net）。
5. 独立的抓包与 TCP_INFO 组件：限目标、限大小的环形抓包，**仅报头**并解析报头边界、记录原始 wire length；
   TCP_INFO 必须取自同进程的正确控制 socket FD，并用端点校验。
6. 总占用硬上限 3,000,000,000 字节，默认 256 MiB；实际 /data 分区剩余空间保护（建议 ≥512 MiB）。
   环形段、故障包、pcap、helper 输出、lastboot、未完成 `.tmp`、导出副本统一计入；既有 diplay.log 等诊断文件的
   实际占用一并计入（只计不删）。写入前先预留；全过程不越界；清理只删除本模块明确拥有的文件。
7. 原始日志不删改不遮盖，不放宽 Redactor；需要副本时原样保存；默认只存私有目录，不上传、不建外部镜像。
8. 既有受保护 `.so` 与 `geely-usb/helper.dex` 逐字节不变；新增组件独立构建、独立校验，不靠放宽旧门禁通过。
9. 未采到的字段写 `DENIED/MISSING/...`，不写 0 冒充正常；能力未实机验收须标明。

**明确不做**：不修断联、不改蓝牙路由/USB/热点/固件/认证、不改既有 native 与 helper.dex、不做 UI 改版、
不发布 APK（正式构建与发版测试由本机 Codex 负责）、不操作车辆。

**验收（本轮可执行部分）**：宿主自动化测试要能区分 read / 半帧 / handler / write 卡顿与故障前后冻结；
覆盖配额边界、并发触发、导出双份、临时文件与重启遗留、配额缩小/磁盘满/越界配置、路径与符号链接安全、
只清理本模块文件；报头解析覆盖 IPv4/IPv6/TCP options/扩展头/分片/VLAN；BPF 过滤用 cBPF 解释器验证；
模块既有测试、编译、适用 lint；独立 agent 基于实际 diff 审查。实机能力、性能与真实业务验收不在本轮。

## 2. 现有架构与改动位置

| 现有入口 | 事实 | 本任务改动 |
|---|---|---|
| `shared/.../airplay/AirPlaySession.kt` `runControl`（:349-433） | 单线程：read→decrypt→parse→`airplay rx`→handle→`airplay tx`→write，flush 在批末 | 插入探针调用（只写数值，不加锁、不做 I/O） |
| `AirPlaySession.sendCommandLocked`（:196-228） | 事件通道写 | 记录事件通道写入口/出口 |
| `AirPlaySession.closeAfterFailure`（:137-148） | 会话终止 | 通知 hub 会话结束（证据原因） |
| `network/CarPlayVpnService.acceptLoop`（:251-307） | 控制 TCP accept | 交由 hub 打开控制 socket 记录（端口与 socket 引用，用于 TCP_INFO） |
| `airplay/StreamReceiveStats.flush`（:81-107） | 5 s 窗口统计 | 将 readMax/interArrivalMax 送 hub（媒体间隙触发） |
| `airplay/NtpClock.kt` | 偏移在 clockLock 下计算 | 新增 volatile 只读快照 |
| `orchestration/CarPlayController.kt` `connectionDiagnostic`、媒体租约 report（:1066-1068） | 连接阶段与 A2DP 动作 | 一行转发给 hub（只记录） |
| `compat/GeelyUsbOemBridge.java` | 固定 helper 启动、0x16 事务 | 新增独立 `GeelyForensicsBridge`，只复用其事务执行方法；不改既有协议 |
| `shared/build.gradle` helper DEX 任务 | 产出 `geely-usb/helper.dex` | 新增并列任务产出 `geely-forensics/helper.dex`，不改既有 helper.dex 内容 |
| `shared/src/main/jni/Android.mk` | 4 个受保护模块 | 追加独立模块 `diplay_forensics`，既有模块定义不动 |
| `common/.../CarPlayHostActivity.kt` | Host 生命周期 | 启停 `ForensicsRuntime`（最小接线） |

新增包：`shared/.../forensics/`（探针、看门狗、证据读取、TCP_INFO、hub）、`common/.../forensics/`（配额存储、
故障包、记录器、运行时）、`compat/GeelyForensics*.java`（helper 与 bridge）、`jni/diplay_forensics*.c`。
新增构建校验：`scripts/verify-geely-forensics-apk.py`（既有受保护 `.so` 与 `geely-usb/helper.dex` 逐字节不变，
仅允许新增声明的 forensics 资产并单独校验）。持久契约见 ADR-0016。

## 3. 分步开发与自测计划

| 切片 | 内容 | 自测 |
|---|---|---|
| S1 | shared：`ControlStageProbe`（无锁环形 + 实时状态）、`ForensicsHub`、AirPlaySession/VpnService/Stats/NtpClock 接线 | 用真实 `AirPlaySession` 跑 loopback：不发数据、只发半个请求、handler 阻塞、写回阻塞（peer 不读），断言阶段序列与状态区分 |
| S2 | shared：`StallDetector`（纯逻辑）与 `ControlProgressWatchdog` 线程 | 可控时钟单测 T1–T8；与 S1 联测：看门狗在 EOF 前触发且分类正确；看门狗不持业务锁 |
| S3 | shared：`/proc` 解析与采样、线程快照（超时）、TCP_INFO 解析与 FD 端点校验、能力状态 | 用临时目录模拟 /proc 文件、缺失与拒绝；栈快照超时；FD 校验拒绝错端口 |
| S4 | common：`ForensicsQuota`/`ForensicsStore`：预留、原子提交、`.tmp` 恢复、保留优先级、只删自有文件、符号链接安全、StatFs 保护、硬上限钳制 | 真实小配额文件测试；并发预留；导出双份计入；配额缩小；磁盘满（注入可用空间）；越界配置钳制到 3e9 |
| S5 | common：`IncidentRecorder`、黑匣子段、`ForensicsRuntime` | 触发→早冻结→后窗口→关闭冻结；去重/冷却；重启遗留；空间不足降级标记 |
| S6 | compat：`GeelyForensicsHelper`/`GeelyForensicsBridge`、独立 helper DEX 任务 | 命令构建与参数校验单测；helper 参数解析/路径限制；DEX035 由构建产出 |
| S7 | native：TCP_INFO/端点 JNI、报头解析、BPF、pcap 环形、抓包循环；新增校验脚本 | 宿主 C 测试（clang）；NDK 构建 4 ABI 成功；校验脚本对构造 APK 的正反例 |
| S8 | 生命周期接线、文档（ADR、BUILD、本记录）、审查材料 | 既有 shared/common 全量单测、编译、lint；独立 agent 审查 |

回退：功能整体由 `RuntimeDiagnostics.enabled()` 与车型匹配（API18/C3ALFUS/完整 H53）门控；独立分支可整体不合并。

## 4. 进度

- 2026-12-04 14:03Z：TaskStartSnapshot 已存（task 目录）；fetch 确认 origin/main=d5d3c4c；建分支。
- 2026-12-04：完成本记录（需求/架构/计划）与 ADR-0016（Proposed）。
- S1/S2 完成：`forensics/ControlStage|StageRing|ControlSessionProbe|ForensicsHub|StallDetector|ControlProgressWatchdog`；
  `AirPlaySession` 在 read/解密/解析/handler/write/flush/关闭/事件通道写处记录阶段（原日志与写出语义不变）；
  `StreamReceiveStats.flush` 转发窗口最大值；`NtpClock` 发布 volatile 手机时钟映射。
  Mac 验证：`./gradlew :shared:testDebugUnitTest --tests 'com.shilapi.xcertplay.forensics.*' -PgeelyPerformanceStage=B`
  → ControlStageForensicsTest 6/6、StageRingAndDetectorTest 5/5 通过（真实控制循环 loopback：无数据读等待、
  截断请求半帧、阻塞 handler、对端不读写回阻塞、EOF、本地关闭在 read 中报错各自可区分）。
- S3 完成（5d2a49b）：`EvidenceStatus|ProcNetReader|TcpInfoProbe|ThreadSnapshot|ControlTcpSampler`；/proc/net/tcp{,6}（含可选
  rto/ato/cwnd/ssthresh，单位 clock_t）、snmp/netstat 增量、线程 stat/wchan、限时 Java 栈；TCP_INFO 仅在同进程 FD 的
  getsockname/getpeername 端口与 socket 一致时采用；T4 需连续样本。EvidenceReadersTest 9/9。
- 独立审查 S1/S2（父会话，`INDEPENDENT-CODE-REVIEW-S1-S2.md`）5 项全部认同并整改：
  1) StageRing 跨圈混合：槽位 CAS 所有权（忙标记 −(seq+1)），落后/冲突写者丢弃并计入 droppedByContention，不等待；
  2) 看门狗先发布 owner 再 start，可注入线程工厂；
  3) probe 绑定创建它的 Installation，各自登记表，uninstall 用 CAS，旧会话关闭/结束只回旧 owner；
  4) 加密帧尾与 RTSP 请求尾分别计龄，公布最早者，trickle 不再重置；
  5) 本地已请求关闭后的异常记 LOCAL_CLOSE，CLOSE.c 保留原始异常类别，原日志文本不变。
  有效失败证据：临时恢复各原行为后，对应回归（lappedWriter/busySlot/reviewerStress/watchdogSurvives/staleSessionClose/
  trickled/cipherTail/localClose）均失败，恢复修复后全部通过；staleUninstall 的检查-清空竞态无法按序列确定性复现，
  由 CAS + 分代登记表在结构上消除。均为隔离组件宿主测试，不代表 API18/实车。
  回归：shared 908（4 跳过：3 NativeChaCha 宿主 JNI 未供给 + 1 macOS 端口语义）、common 245，0 失败。
- S4 完成（d8c9f72）、S5 完成（4fc724c）：`ForensicsStore/IncidentBundle/ForensicsArtifacts`（统一预算、物理块与条目计费、
  原子提交、恢复、导出、64 KiB 应急日志、黑匣子 + lastboot）；`IncidentRecorder/ForensicsRuntime`（无锁有界信号队列、
  单 worker、早冻结→后窗口→终冻结→提交、冷却/日上限/降级预算、helper 输出预先计入包预留）。
- 存储独立审查（`INDEPENDENT-STORAGE-REVIEW.md`）3 项整改（568c931）：剩余空间扣除开放预留未兑现部分；导出源包只读租约
  覆盖全过程；启动恢复只重命名、符号链接只解除、不写任何文件，恢复事实写入固定容量应急日志。旧实现下 6 项回归失败
  （含通过链接标记覆盖旧应用日志、导出淘汰自身源包、floor+2MiB 下第二个 2MiB 预留被批准），修复后通过。
  既有 2 处断言 RECOVERED_INCOMPLETE 标记的测试按审查要求改为断言“只重命名、无新增文件”；recorder 低空间边界因
  黑匣子未落盘承诺现被正确扣除而上调 64 KiB（注释说明）。
- R2 独立复审 S3 两项整改（beb3099）：TCP_INFO 改为单次 native 调用在 dup 固定的描述符上校验完整四元组后取样
  （新增独立 `libdiplay_forensics.so`，Android.mk 追加独立模块，旧 4 模块未改）；/proc 行保留规范化地址并按完整四元组
  归属，歧义 INVALID、未知 MISSING。宿主 C 真实 fd 测试 `shared/src/test/native/forensics_socket_test.c`（cc 编译运行）
  覆盖取样前/固定后关闭复用、同端口异 IP，并复现旧两次调用契约缺陷；Kotlin 旧“首行”规则临时恢复时归属测试失败。
  ThreadSnapshot 存活采栈线程硬上限 2，饱和返回 SKIPPED 不再创建线程。
  NDK：`:shared:assembleGeelyUsb -PgeelyPerformanceStage=B` 4 ABI 编译新模块通过（-Werror，含 Linux TCP_INFO 分支）。
  macOS 无 Linux TCP_INFO，宿主仅验证身份部分；Linux getsockopt 路径待设备验证。
  全量：shared 910（4 跳过同前）、common 275，0 失败。
- 存储 R2 + 记录器独立审查整改（INDEPENDENT-STORAGE-REVIEW-R2 / INDEPENDENT-RECORDER-REVIEW）：
  1) 0f2acdf 剩余空间：可用快照与“已兑现”扫描非原子且写者不持锁、黑匣子非单调 → 保守扣除全部开放预留；
     latch 交错回归（B 持旧快照、A 经已开流写满）旧实现批准、现 LOW_SPACE。代价：开放预留已落盘部分重复计，受其大小约束。
  2) 7e0c934 命令总 deadline：exitValue 有界轮询（API18 无 waitFor(timeout)），超时销毁+有界清理，读流异常入状态；
     真实子进程（关 stdout 后 sleep 2s，50ms）旧实现 OK、现 TIMEOUT 且总耗时受限。
  3) 517d77d 提交结果：仅 manifest 完整写出且 fsync 成功并正式 rename 才 Committed，否则 .incomplete/保留 .tmp + 原因；
     记录器按真实结果计数并写应急事实；fsync 失败逐文件标 *_NOT_SYNCED；目录 rename 在 API18 无目录 fsync 如实标注。
     helper 外部目录有界 finalize（拒链接/特殊文件，文件数/字节上限删除超额，逐文件 size+SHA256）；IncidentVerifier 识别篡改；
     capture.freeze 异常持久化；控制器阶段文本兼容 `X` 与 `CarPlayStatus$X`（车上 diplay.log 为后者），失败/激活/拆除清 join-wait。
     旧行为下 5 项回归失败（真实 I/O 失败注入）；采栈上限已在 beb3099，新回归两版均通过、证明 recorder 走同一上限。
  4) 本提交 runtime 代次：进程级 owner 覆盖 setup/run/收尾，stop 不等待，停止中 start 排队由旧 worker 收尾后启动；
     setup 各副作用前检查取消，hub 在 owner 锁内且仍运行时安装；teardown 释放黑匣子预留；capture 启动失败入能力表。
     latch 交错回归旧语义下 2 项失败，修复后通过。
  common 全量见下次状态。
- 父会话补充（PARENT-REVIEW-PENDING.md sha256 3716f678b2f5a7d64577b5f7dd0f346fbcad4feb7ff63fc41022647a922c9aba，2026-12-04T14:56Z 读取）：
  1) 1a94ccd TCP_INFO 同代次保护：native 返回后复查 Java Socket，已关闭则 INVALID("closed_during_sample")；注释更正四元组非跨代唯一；
     注入“采样期间关闭但返回有效结构”的回归旧行为 OK、现拒绝，未关闭样本仍 OK。
  2) 抓包租约心跳改为每代次独立守护线程（1 s），不再由被冻结阻塞的 worker tick 发出；teardown 中断不等待；能力表记录
     beats/failures/最近成功。慢 helper（3.2 s）冻结场景旧实现心跳 0 次、现 >= 2 次；停止后心跳停止。S7 helper 租约超时取 10 s。
- S6 固定 uid0 helper（开工前 PARENT-REVIEW-PENDING.md 复核 sha256 未变 3716f678…aba，2026-12-04T15:01Z）：
  `compat/GeelyForensicsPolicy`（固定 11 参数协议：模式仅 snapshot；deadline 窗口 ≤10 s；lease 路径唯一形式
  `files/geely-forensics/snapshot-<nonce>.lease`；boot_id；appUid 10000–19999；tid ≤16 去重；输出仅允许开放包
  `forensics/incidents/.tmp-incident-*/(early|final)/helper`；≤4 MiB、≤32 文件；仅 API18/C3ALFUS/完整 H53）；
  `GeelyForensicsHelper`（app_process 入口：硬 halt 看门狗 → uid0+平台 → 参数 → lease → boot_id → pid 实 uid 与进程名 →
  输出目录规范路径/空/属主为 appUid → 以 root 只读收集进内存 → 再查 lease → setgid/setuid 降为 appUid → O_EXCL|O_NOFOLLOW 0600
  建文件；不改任何系统状态）；`GeelyForensicsSnapshot`（线程 stack/wchan/stat/status/syscall、/proc/net、dmesg、
  logcat main+system 原样、dumpsys wifi；写者自身强制字节/文件上限并保留状态文件槽位，逐项 OK/MISSING/DENIED_OR_UNREADABLE/
  TIMEOUT/TRUNCATED_*）；`GeelyForensicsBridge`（固定命令 ≤900 字节、单飞、等待 ≤deadline+1 s，超时立即删 lease 使 helper
  不再写，飞行标志待 Binder 返回才释放；本地先做与 helper 相同的校验）。`GeelyUsbOemBridge.execute` 仅由 private 改为包内可见，
  协议不变。独立 gradle 任务产出 `geely-forensics/helper.dex`（仅三类，android-18 stubs，DEX035 24,948 B）；
  `geely-usb/helper.dex` 与基线 d5d3c4c 构建逐字节一致（sha256 13d1e162…493d）。common `GeelyForensicsBackends` 适配；
  store 计入 `files/geely-forensics`（只计不删）。
  设计修正（测试发现）：日志洪泛先耗尽预算导致 /proc/net 为空 → 改为先收小而关键项（线程、/proc/net）再收命令输出。
  测试：shared GeelyForensicsHelperTest 15/15（含真实子进程截断/超时/退出码、桥接超时边界 2.9–6 s 与单飞）、
  common forensics 47/47（真实 runtime→recorder→bundle 路径：OK 输出入包、UNAVAILABLE 记 DEGRADED）。
  未执行：Dalvik/app_process/Libcore 反射（lstat/open/setUid）与 OEM 桥实机路径；补充组 Groups 在降权后仅记录未清除（API18 Java 无 setgroups）。
- S7 独立报头抓包（6aa3b4a）：
  native `forensics_capture.{h,c}`（加入独立模块 diplay_forensics，`-fvisibility=hidden`，仅导出两 JNI 入口）：cBPF 仅放行
  IPv4/IPv6 并把内核拷贝截到 192 B；用户态解析 IPv4（版本/IHL/总长/分片偏移）、IPv6（载荷长、逐跳/路由/分片/目的选项/AH，
  ESP 仅留 SPI+序号、无下一头停止，链长 ≤8）、TCP 数据偏移、UDP/ICMP/ICMPv6 定长头；只写到最后一个已识别报头末尾
  （keep ≤ caplen 且 ≤ IP 声明长度，链路填充不写），原始长度取 recvmsg(MSG_TRUNC)。pcap LINUX_SLL A/B 环（段上限、轮转截断另一段）。
  抓包循环：root 建 AF_PACKET+过滤+bind 热点接口、以 O_NOFOLLOW 打开目录/租约并校验属主=app uid，然后 setgroups(0)+setresgid+setresuid
  降为 app uid 且确认无法回到 root，之后才 openat 输出；租约计数 10 s 不变、被截断/不匹配、寿命到期即停止；每秒 status.txt（含内核丢包）。
  Java `GeelyForensicsCapture`（helper dex）：capture-check 同步校验（uid0/H53/协议/boot/租约/目录属主/库属主 system|root 且组/他不可写），
  capture 分离运行（标准 FD 全部重定向）；`GeelyForensicsBridge.startCapture` 先 check 再 launch，任一失败取消租约；`CaptureLease` 定宽计数原地重写，
  取消先截断再删除（已打开描述符立即可见）。
  App 侧 `GeelyPacketCapture`（ManagedCapture）：store 预留 2×段+状态+条目；接口固定名单 ap>softap>swlan>wlan；无接口/拒绝/忙 30 s 后重试（新 nonce、
  先删本模块旧 capture-*）；心跳续租、每 5 s 读 helper 状态；`PcapWindow` 常量内存按时间窗导出（跨段时间序、忽略正在写的残尾、损坏记录止步并报告），
  超预算丢最旧并注明实际起点；复制期间段轮转（rotations 变化）标 CHANGED_DURING_COPY。记录器：early 导出 [触发−120 s, 现在]，
  final 只导出 early 未覆盖部分；每阶段 ≤ min(剩余/2, 12 MiB)。非 H53：仅状态对象，不重试。
  设计修正（测试/门禁发现）：整段复制会被 24 MiB 包预算截掉最新端 → 改为时间窗导出；strncpy/CMSG_NXTHDR 引入 API21 符号
  （__strncpy_chk2/__cmsg_nxthdr）会使整库在 API18 加载失败（连带 S3 TCP_INFO）→ 去除，fortify 符号限于受保护库在车上已导入者；
  内部 fx_* 符号被导出 → 隐藏。
  门禁 `scripts/verify-geely-forensics-apk.py`（纯 Python）：基线全部 .so 与 geely-usb/helper.dex 逐字节一致；新增仅限 4×libdiplay_forensics.so
  + geely-forensics/helper.dex；ELF 机型/导出恰为两 JNI/DT_NEEDED⊆libc,libdl,libm/导入 ⊆ API18 允许表；helper dex 仅 GeelyForensics 四类。
  自测 8/8（每条拒绝规则在构造输入上触发）。同路径干净构建（删除 shared/.cxx 与 build 后分别构建 d5d3c4c 与本分支）：17 项受保护条目全部一致，
  新增恰为 5 项声明条目，门禁通过；跨路径构建因 build-id/路径嵌入不可比（与既往 Mac/Windows 结论一致），正式比较须在 Windows 同一检出路径。
  测试：宿主 C（ASan/UBSan）过滤器解释执行、IPv4/IPv6 正反例与 30 万轮模糊（keep ≤ caplen/总长）、环形轮转、租约解析 PASS；
  tcpdump 可读两段并显示原始长度 1400；shared 20/20、common forensics 59/59；NDK 4 ABI -Werror 通过。
  红证据：final 窗口改回整段预窗口时回归失败（“final starts where the early export started reading”），恢复后通过。
  未执行：AF_PACKET/BPF/降权/接口选择与 API18 dlopen 的真机路径；BPF 截断与 MSG_TRUNC 长度仅宿主模拟。
- 父会话补充（PARENT-REVIEW-PENDING.md sha256 59c2536958f3…9b08，2026-12-04T15:26:58Z 读取；INDEPENDENT-HELPER-REVIEW.md 7578a715…29ee、
  STORAGE-INTEGRATION-NOTE.md e7da0fd5…7f31 全文读取）。第1、2段（closed_during_sample、心跳饿死）已在 1a94ccd/f270acb 关闭，未回改。
  1) 存储集成 P1：根因=旧日志只按当前大小计、无正常增长承诺。新增 `ExternalProducer`（计费 max(实际, 正常上界)，上界未兑现部分同时从
     分区下限扣除）与 `LegacyProducers` 固定清单（依据各自源码）：会话日志 8×(ceil_B(512KiB+2101)+B)（写前判断 + Redactor 700 UTF-16→≤2101 B，
     copyTo 覆盖先删）；wifi-disconnects 2×ceil_B(500×4KiB)+3B（AtomicFile 备份与新文件并存；最坏记录实测 <4KiB）；B 阶段 frame-trace 64MiB+9B
     （外部不可用则 files/，另一路径按实际）；audio-captures 按实际，私有/外部 marker 时另加 3×(16MiB+B) 会话余量并标 ENABLED_UNBOUNDED
     （生产者自身无跨会话上限，如实报告，不改其语义）。helper 程序区（dex/VM 缓存/租约）界定为代码、不计入诊断上限，但打开前按
     12MiB 余量做分区下限检查（不声称 VM 缓存上界，能力表报告实际 programAreaBytes）。
     回归（真实 SessionLogFile 多字节跨块与 8 份轮转 + 真实 WirelessDisconnectReport AtomicFile 重写、并发采样峰值，24MiB 小配额）：旧“只计实际”
     配置峰值超限（缺陷复现），新配置全程 ≤ cap，旧日志文件集合/阈值语义不变；超大遗留按实际全额；生产者余量阻止超出下限的预留。
  2) helper 审查 P2-2：persist 返回结构化结果；状态文件失败→FAILED:status_write_*，零证据→FAILED:no_evidence_written，任何写失败→DEGRADED 带首个失败；
     红证据（旧代码）：全部 create 拒绝得到 GEELY_FORENSICS_OK:files=0 bytes=0 items=4。
  3) P2-3：helper 每个文件前复查租约（取消后不再创建任何文件，含状态文件）；桥接超时删租约后有界等待 2 s：返回即 TIMEOUT:writer_stopped，
     否则 TIMEOUT:writer_unconfirmed；传输异常标 ERROR:transport_*。helper 输出改写到 store 预留的 forensics/helper/out-<nonce>（策略只允许此形式），
     确认退出后才整体移入包（adoptExternalDirectory 先在包预留上申领）；未确认则留在包外并保留其预留，直到进程级在途调用结束
     （传输异常另需过 helper 自身硬截止）再删除并释放；停止时有界等待 12 s，仍未确认写入应急日志；下一代启动按 writerIdle 删除或重新预留遗留。
     红证据（旧代码，暂存工作区后运行）：未确认写者的输出位于包内（断言 "nothing of the unconfirmed writer inside the bundle" 失败）。
  4) P2-4：在途槽改为进程级静态 FLIGHT（快照与抓包启动共用），awaitIdle/flightIdle；红证据：两实例各发起一次 OEM 调用（calls=2）。
  5) groups_after_drop 改为降权后采样，不可读记 UNKNOWN_*。
  预期契约变更（非放宽）：成功 token 增加 truncated/skipped 字段；传输错误前缀 transport_；helper 输出路径断言改为 helper/out-<nonce>。
  全量：shared 935（4 跳过同前）、common 313，0 失败；门禁自测 8/8。
- 续接（2026-12-04 15:49Z 读取 PARENT-REVIEW-PENDING.md sha256 57675d05a3aa…934a8c；INDEPENDENT-CAPTURE-REVIEW.md bba3ccc2…83c1；
  linux-packet-length-proof.json；16:01Z 额度重置后复核 hash 未变）。S7 早审四项整改：
  1) P1 仅目标：cBPF 改为 IPv4 TCP 且源/目的端口=控制监听端口才 192 B（非首分片、802.1Q/ad 仅 64 B 计数不写）；IPv6 内核宽收，
     用户态解析扩展头后 `fx_target_match` 写盘前判定；非目标（其他端口/UDP/ICMP/分片/VLAN/未解析）只计数。控制器把实际
     监听端口（7000 或回退端口）发布到 `ForensicsHub.controlListenerPort`，端口变化即换代重启抓包。宿主 cBPF 解释器按真实报文执行：
     双向 SYN/SYN-ACK/FIN/RST、IPv4 选项、IPv6 扩展链正例；其他端口、UDP 到控制端口、ICMP、分片、ARP、VLAN 负例。
  2) P1 稳定冻结：A/B 同路径截断重写改为追加式编号段 `seg-<10位>.pcap`（O_EXCL|O_NOFOLLOW 新建、永不原地截断、保留数超限 unlinkat 最旧、
     写失败即弃段）；导出先 pin（每段只打开一次），扫描与复制均用同一描述符定位读取。回归：plan 后删除最旧段、创建新段、当前段追加，
     导出与计划逐字节一致；原地截断（写者不再做）则复制报 EOF 而非混写。抓包预留 = 段数×段长 + 冻结钉住余量（12 MiB+1 段）+ 状态/条目。
     覆盖水位改为微秒，仅在 copyStream 成功后按已导出最新包时间 +1 µs 前移；空/失败/NO_BUDGET 不前移并记 WINDOW_GAP；
     首次请求的窗口起点保存复用（修正两时钟重算漂移）；保留/缺号/晚启动均写 GAP。
  3) P2 原始长度：启用 PACKET_AUXDATA，orig=tp_len；无 auxdata 用 IP 声明长度（计数 orig_ip_declared），再无则 caplen（orig_unknown）；
     caplen=min(recv 返回, 缓冲)，parser 只读 caplen。宿主用例按父会话真实原语（BPF 192 → recv 192，aux 1059）。新增 Linux root
     集成测试 `forensics_capture_linux_test.c`（真实 fx_capture_run 于 lo：目标/非目标、SYN/FIN、orig=IP 总长、仅报头、EXITED）——Mac 仅 NDK
     语法检查，未运行（交父会话 WSL）。
  4) P2 启动/退出确认：native 先以 root 打开属主校验目录并 O_EXCL|O_NOFOLLOW 建 status.txt 后 fchown 给 app，再做 lease/接口/socket/过滤/bind，
     每阶段失败写 FAILED stage/errno，运行 RUNNING，退出 EXITED，均带 nonce/pid；排空有界（4096 包/200 ms）。App：LAUNCHED 只是 STARTING，
     须见本 nonce RUNNING（10 s 内）；FAILED/EXITED/超时/写者消失/换端口 → STOPPING：取消租约但保留预留与目录，直到确认写者不在
     （/proc/*/cmdline 不含该 nonce；未知时仅终态或寿命兜底）；LAUNCH_UNCONFIRMED 同样保留；从未启动才立即释放；上一写者未确认前
     不叠加新 run（WAITING_FOR_PREVIOUS_WRITER_EXIT）；下一代按目录名 nonce 认领遗留，存活则保留预留。
  另：抓包代码拆为独立 `libdiplay_capture.so`（只由 root helper 加载），App 加载的 `libdiplay_forensics.so` 仅导入 close/dup/getpeername/
  getsockname/getsockopt/memcmp 与已在车上使用的 fortify 符号；capture 库 *at 调用（openat/unlinkat）未在车上验证，失败只影响抓包。
  门禁改为两库各自导出/导入表，新增声明条目 8 个 .so + helper dex。测试：宿主 C ASan/UBSan PASS；shared forensics 59 全过；
  common forensics 79/79；门禁自测 8/8；NDK 4 ABI -Werror。S8：Host 接线、控制器事件转发、窗口覆盖/缺口报告与 WindowSpanTest 4/4。
  未执行：真实 AF_PACKET/降权/API18 dlopen/车机。
- S8 启动竞态（父会话确认：AirPlaySession 只在开始时 openControl 一次，旧 Runtime 在异步 setup 末尾才 install hub）：
  `launchLocked` 在 owner 锁内同步执行 `prepareMemory()`——仅内存：StageRing + 有界 `DeferredSink`（1024 条，超出计数丢弃）+ hub 安装 +
  看门狗启动；磁盘/恢复/黑匣子/backend 仍在 worker 异步，最后 `early.attach(recorder)` 按序重放缓冲。代次在 attach 前退出：discard 并在
  startupStatus 记 early_signals_dropped=N；能力表记 earlySignalsReplayed/Dropped。不等待诊断准备，不阻塞业务（调用方只付一次约 0.8 MB 环分配与线程启动）。
  回归 `StartupRaceTest`（真实 loopback AirPlaySession，latch 卡住 backend）：setup 期间会话已有 probe 与 HANDLER_EXIT 等阶段；
  释放后同 serial 的 control_open、阶段与 probe 出现在提交包；EOF + 停止于 setup 期间有界丢弃并报告。旧 Runtime 下两项均失败（暂存验证）。
  契约变更（按审查要求）：`ForensicsRuntimeGenerationTest` 原断言“setup 期间 hub 为 null”改为“hub 始终属于唯一 owner 代次”。
  全量：shared 937（4 跳过同前）、common 326，0 失败。
- 父会话补充（PARENT-REVIEW-PENDING.md sha256 d72fcae8c2f6…，2026-12-04T16:14:52Z 读取；INDEPENDENT-HELPER-REVIEW-R2.md f4957d4b…；
  LINUX-NATIVE-PROBE.txt：父会话在 WSL root lo 上真实编译运行本分支 forensics_capture.c + linux 测试，capture EXITED、auxdata 全真实长度，
  仅因夹具未读即关闭产生 RST 而 fin>=2 失败）：
  1) Linux 夹具：改为读完后 shutdown 双向（FIN），另加“未读即关闭”第二条目标连接作为 RST 正例；FIN 断言不变（syn>=4、fin>=2、rst>=1）。
  2) R2 P1-1：floor 扣除生产者完整承诺 max(actual,bound)（不再 bound-actual，避免旧 available+新 actual）；checkOutsideBudget 同步。
     latch 回归（快照后、扫描前生产者长满）旧代码批准、现 LOW_SPACE。
  3) R2 P1-2：logs 按槽计：会话日志 Σmax(a_i, 槽上界)+一次轮转复制 max(最大 a_i, 槽)，Wi-Fi 2×max(base,bak,名义)，未知文件按实际，加目录块。
     回归（9 MiB 遗留 previous-7 + 空 active + 取证填满 + 真实追加/轮转）旧代码峰值 69,627,904 > cap 67,108,864，现 ≤ cap。
  4) R2 P2-3：helper 调用前持久化 `helper/out-<hex>.claim`（boot_id、elapsed-realtime 截止=现在+10 s 窗口上限+2 s、最大字节/文件，fsync），
     与输出同一预留；释放证据：/proc 无带该 hex 的进程（跨 App 重启有效）、本进程调用已返回（传输异常另需过截止）、claim 属另一 boot、
     或活性未知且同 boot 已过截止（elapsed 域，App 墙钟/单调跳变不计）。新进程启动先按 claim 重新预留完整承诺；预留失败则停止开新
     incident（SKIPPED_UNRESERVED_LEFTOVER_WRITER），不提前删除。回归 HelperRestartRecoveryTest 3 项；旧代码（新进程 flight 空闲即删）红。
     Backends 的 writerAlive 传 hex（bridge 只接受 32 位 hex；传 "out-…" 会被判为不存在）。抓包默认时钟改 elapsedRealtime，stop 等待用 nanoTime 实时上界。
  5) audio marker：能力表新增 hardCapGuarantee；私有持久 marker 存在时 NOT_GUARANTEED（前置条件：marker 不存在，需现场核验），不改旧生产者。
  6) 交接：候选 45/1.2.13-FORENSICS `scripts/geely-forensics-45.init.gradle`（合并清单已核 45/1.2.13-FORENSICS），`docs/FORENSICS-45-20261205.md`
     精确 Windows 构建/门禁命令与数据上限清单；门禁扩为保护基线全部 assets；`scripts/linux-packet-length-probe.py`（父会话原语工具，原样）。
  全量：shared 937（4 跳过）、common 332，0 失败；门禁自测 8/8。
- 父会话最终复审 902ae8f 不通过（PARENT-REVIEW-PENDING.md sha256 ab79988b3f9c…3609；FINAL-CORE-REVIEW.md a7dad4f8…e5fe；
  FINAL-STORAGE-REVIEW.md ee3a13ea…edf，2026-12-04T16:46Z 读取）。旧 READY 存为 READY-FOR-REVIEW-902ae8f-superseded.json。七项整改：
  1) [P1 pin 预算] 根因：pin() 打开全部段并持有到 close（12 段×4 MiB 全钉，余量仅 16 MiB）。修复：`PcapWindow.planFrom` 由新到旧逐段打开，
     在覆盖窗口起点/达到字节预算/达到 pinLimit=min(ceil(12MiB/段)+2, 段数+1) 时停止，规划后立即关闭不在导出范围的段；抓包预留改为
     段数×段长 + pinLimit×段长 + 元数据（默认 12×4 + 5×4 MiB）。导出仍持 FD 时 run 的预留不释放、目录删除延迟到 close；写者已确认
     消失但被钉住不再阻止新 run。回归：13 段只钉 ≤4（旧 pin 钉 13）、预留 ≥(12+5)×4 MiB、结束 run 的目录/预留在导出关闭后才回收。
  2) [P1 债务先于分配] 根因：Runtime 先 EmergencyLog/BlackBox 后恢复旧 helper 承诺，失败只禁 incident。修复：`ForensicsStore.adoptDebt`
     （已存在义务，从不拒绝，按开放预留计入配额与 floor）；`HelperDebts`（自 IncidentRecorder 抽出）与 `GeelyPacketCapture.restoreLeftovers`
     在 setUp 最前（任何新分配、bridge 打开之前）用 /proc 活性恢复旧 helper/capture 承诺；此后所有类别预留统一 fail closed。
     回归 RuntimeDebtOrderTest（真实 Runtime 次序、紧 cap、旧 helper 存活并迟到写满）：旧代码 BlackBox 先获批（红），现 SKIPPED 且 charged ≤ cap。
  3) [P1 非阻塞] 根因：DeferredSink.attach 在与业务共享的 monitor 内重放。修复：`ForensicsFront`——业务入口只构造不可变 Fact 投递到无锁
     有界队列（满即计数丢弃、unpark 唤醒），代次 worker 单消费者 drainTo(recorder::record)。红：旧 DeferredSink 回放卡住时业务线程 BLOCKED；
     现 ForensicsFrontTest 业务调用 <1 s 返回。
  4) [P1 代次] 根因：A 收尾中 start B 只记 pending 返回 null。修复：start 时 B 立即 prepareMemory（hub/看门狗/队列），A 已开 probe 的关闭仍归 A；
     A 退出后同一 B 对象启动磁盘 worker；stop 丢弃排队 B 的前端并计数。回归（真实 loopback 会话）：A setup 卡住→stop→start B→会话属 B→
     释放后 B 包含同 serial 的 control_open 与 HANDLER_EXIT。契约变更：排队 start 返回 B（QUEUED_FRONT_READY），两处代次测试相应改断言。
  5) [P2 时间] Fact 携带生产者时刻（单调+墙钟+序号），recorder.record 用原时刻建 Signal/Trigger；另记 earlySignalsMaxDelayMs。
     红：旧回放把 T 的 session_end 记为 T+5 s；现 openedMonotonicNs = T。
  6) [P2 统计] native 记录读取成功/失败次数与 errno，每秒及退出/失败前各补采一次；状态为 OK/NOT_SAMPLED/ERROR/PARTIAL，未采样不再输出 0。
     红：父会话真实 851 ms 运行 written=20 而 kernel_packets=0。宿主 C 覆盖四态；Linux 测试断言短运行 kernel_stats=OK。
  7) [活性] writerAlive：仍存在的进程 cmdline 读不到 → UNKNOWN（null），进程在列举后消失才忽略。红：权限拒读时旧代码 FALSE。
  另：父会话源级核验 API18 bionic 含 openat/unlinkat（不改 syscall）。全量：shared 938（4 跳过同前）、common 340，0 失败；门禁自测 OK；NDK 4 ABI。
- 父会话复审 54bffc2（PARENT-REVIEW-PENDING.md sha256 3ef35a77e33e…2e0）两项阻断 + 一项文档：
  1) API18 链接：ForensicsFront.drainTo 用 AtomicLong.accumulateAndGet（java.util.function，API18 无，且无 core library desugaring）。
     新增 `scripts/check-api18-bytecode.py`：对 D8（--min-api 18，lib=android-18）之后的 DEX 用 dexdump 列出全部方法/字段/类型/父类引用，
     对从 android-18 android.jar 解出的类文件按路径解析（不经 classpath，避免宿主 JDK 冒充）。红：修复前恰报 accumulateAndGet 与
     LongBinaryOperator（D8 亦告警）；改为单消费者写、volatile 读后通过（取证类 446 处引用、helper dex 126 处）。
  2) 抓包遗留债务：根因 restoreLeftovers 用本进程新配置默认段数（256 MiB→12 段≈68 MiB）恢复旧 run。修复：每个 run 启动写者前在同一预留内
     fsync 写 `capture-<nonce>.claim`（boot/段长/段数/写者最大字节）；恢复按 max(实际物理, claim 写者最大)，claim 缺失/损坏/不可读按协议上限
     512 MiB（GeelyForensicsPolicy 的 MAX_CAPTURE_TOTAL_BYTES）；App 端钉住随进程死亡释放，不计入；写者未确认消失前不删除。
     红（旧代码）：64×4 MiB 旧 run 与缺 claim 均只得 71,393,280 字节；真实 Runtime 次序下 BlackBox 获批。绿：≥ claim / ≥512 MiB，BlackBox SKIPPED，证据保留。
  3) docs/FORENSICS-45-20261205.md 改为 5 段×4 MiB=20 MiB 钉住余量并写明 claim 与 API18 检查命令；配额未改。
  native/Android.mk/assets 未改（门禁结论沿用 54bffc2 同路径结果）。全量：shared 938（4 跳过同前）、common 345，0 失败。
- 父会话补充（PARENT-REVIEW-PENDING.md sha256 b44adc515656…，R2 存储预审）：leftoverDebtBytes 的 actual 只计目录，而债务同时把目录与
  同级 .claim 排除出扫描。改为 actual = sizeOf(目录) + sizeOf(.claim)（同一块计费）。红：actual>claim 时少计恰 4096 字节（claim 块）；绿。
- Windows 跨主机可移植性（父会话在 Windows 对 6fc6b79 跑 shared：16 失败/3 跳过，WINDOWS-45-TEST-FAILURES.json；PARENT-REVIEW-PENDING.md
  sha256 4ccb52bb…）。根因两类：
  a) 生产协议用 File.getPath()/getCanonicalFile() 序列化 Android 路径，Windows 主机得到反斜杠/C:\，精确正则拒绝（13 项）。修复：
     GeelyForensicsPolicy 以字符串常量拼接 '/' 生成 lease/capture 目录路径，`wire(File)` 仅把 File.separatorChar 换成 '/'
     （Android 上恒等，设备字节不变）；Bridge 不再发送宿主规范路径，改为显式检查 canonical==absolute（无链接，等价于原防护；
     open() 已保证 filesDir 规范等于 APP_FILES）后发送给定 '/' 路径，协议精确正则不变。新增 wirePathsAreSlashSeparatedOnEveryHost。
  b) 测试夹具依赖 POSIX：/usr/bin/yes、/bin/sleep、/bin/sh → 改为真实 Java 子进程 ForensicsChildProcess（flood/sleep/exit）；
     cmdline 拒读 → 新增确定性 CmdlineReader 接缝测试（全平台），真实权限位版本单列并 Assume POSIX；租约“持有句柄时 unlink”
     （Android/POSIX 语义）单列 Assume POSIX，截断可见性仍全平台断言；EvidenceReaders 拒读部分 Assume POSIX 权限位。无断言删除/放宽。
  预期 Windows 新增跳过（POSIX 专属语义，Mac 上已实际执行通过）：cancelUnlinksTheLeaseEvenWhileTheHelperHoldsItOpen、
  aPermissionDeniedCommandLineIsUnknownOnAPosixHost、readerDistinguishesMissingAndDenied（其 MISSING/OK 部分在跳过前已执行）。
  Mac：shared 941（4 跳过同前）、common 345，0 失败；API18 DEX 检查通过（取证 447 处、helper dex 126 处）；门禁自测 OK；
  native、geely-usb helper 源与受保护条目未改。设备影响：wire() 在 Android 为恒等；Bridge 路径检查语义等价。
- Windows 补充（PARENT-REVIEW-PENDING.md sha256 08ef5598…；WINDOWS-45-TEST-FAILURES.json 更新为 19 项：shared 16 + common 3）：
  c) common：GeelyForensicsBackendsTest 用宿主路径正则 → 改 invariantSeparatorsPath；PacketCaptureTest 规划后 unlink 被钉住段属 POSIX
     语义 → 拆为全平台“轮转+追加”与 Assume POSIX 的“保留 unlink”两测试；StartupRaceTest 依赖异步顺序（probe 先移出登记表、close/end
     事实后投递）→ 以确定性生命周期屏障等待前端实有 ≥3 条事实（能力表新增实时 earlySignalsPending）后再 stop，断言加强为 ≥3，非延时。
  d) 门禁：Windows 44 基线含构建生成的 ART 配置 assets/dexopt/baseline.prof/.profm，随 classes.dex 变化。门禁改为对这两项单独检查
     存在/非空/8 字节格式头与基线一致并在 derivedProfiles 报告，其余全部 assets（含认证/配置）与 .so 仍逐字节保护；新增负例：
     头错误/缺失失败、其他资产改动或新增失败。逐字节条目数按基线实际（Windows 预期 69，含关键 17）。
