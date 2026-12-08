# ADR-0016：车机本地无人值守取证（控制阶段探针、受限存储、固定 helper 与仅报头抓包）

- 状态：Proposed（S1–S8 宿主实现与测试完成，待父会话最终独立审查；实机能力、性能、真实业务验收未执行）
- 日期：2026-12-04
- 作者：Claude（zyx Mac，实现）
- 最后修改：2026-12-09（App 性能 S9：外部输出契约）
- 关联：`docs/aegis/work/2026-12-04-unattended-forensics/20-checkpoint.md`；ADR-0001/0013（固定 helper 与租约模式）

## 上下文

2026-12-04 19:22 的无线 CarPlay 断联已在手机侧确认为"控制通道保活 10 s 超时后由 iPhone 拆除"，但车机侧无法区分
"报文没到 / 到了未读 / 半帧 / handler 慢 / 写回阻塞 / 内核或驱动问题"。原因包括：控制收发行只进 logcat 并在约 75 s
后被覆盖；diplay.log 在约 70–80 min 后被轮转；没有 TCP 状态、线程栈、内核日志或包级证据；手机侧与远程链路不可依赖。
用户要求下一次故障发生时证据已经在车机本地保留。

约束：API18/C3ALFUS/H53；不能修改蓝牙路由/USB/热点/固件/认证；既有受保护 `.so` 与 `geely-usb/helper.dex` 必须逐字节不变；
原始日志不改不遮盖、不放宽 Redactor；总占用硬上限 3,000,000,000 字节（默认 256 MiB），并保护 /data 剩余空间。

## 决策

1. **控制阶段探针**位于 `AirPlaySession` 控制线程内，记录 read、解密/解析（半帧）、handler、write/flush 的入口与出口。
   数据写入预分配的无锁环（原子序号 + 每槽戳），控制线程不加锁、不做 I/O、不分配字符串。
2. **独立看门狗线程**只读原子状态，按控制进度与阶段耗时在 EOF 之前触发；触发只做读取（不重连、不发探针、
   不改 socket 选项、不碰蓝牙/热点）。
3. **统一配额存储**：本模块所有文件位于 `files/forensics/` 下，写入前预留（物理块与目录项计费）；预留 + 实测 + 既有诊断
   生产者 ≤ 配置上限（默认 256 MiB，钳制在 3,000,000,000 字节以内），且分区可用 − 全部开放承诺 − 生产者未兑现余量 ≥ 512 MiB。
   既有生产者按 `max(实际, 正常上界)` 计（`LegacyProducers`，上界依据各自源码）：会话日志 8 份（写前阈值 512 KiB + 单条 ≤2101 B）、
   wifi-disconnects（AtomicFile 新旧并存）、B 阶段 frame-trace（64 MiB 目录上限）。API18 已知报告和 audio-captures 历史动态只读计费，新增写者逐次使用同一 Store 预留，详见下方 S9 契约。故障包先写 `.tmp`，manifest 最后写并 fsync，再原子 rename；启动恢复只重命名。
   清理只针对本模块命名规则内的非符号链接条目。helper 程序文件（dex、VM 缓存、租约）界定为代码，不计入诊断上限，但打开前做
   分区下限检查。
4. **固定 uid0 helper**沿用既有 OEM 桥模式（固定入口、deadline、nonce、boot_id、路径校验、无任意命令），以独立资产
   `geely-forensics/helper.dex` 交付；root 只读收集（线程栈/wchan/stat、dmesg、logcat main+system、`dumpsys wifi`、/proc/net）
   进内存，降为 app uid 后以 O_EXCL|O_NOFOLLOW 写入 store 预留的 `forensics/helper/out-<nonce>`，每个文件前复查租约；
   结果结构化为 OK/DEGRADED/FAILED。写者退出得到确认后才移入故障包；未确认则留在包外并保留预留，直到进程级在途调用结束。
   OEM 调用进程级单飞（跨 Bridge 实例与 runtime 代次）。
5. **独立 native 组件**：App 加载的 `libdiplay_forensics.so` 只做同进程控制 socket 的 TCP_INFO（dup 固定后校验完整四元组再取样，
   返回后复查 Java socket 未关闭；导入仅经典 socket 调用）。抓包为独立 `libdiplay_capture.so`，只由 root helper 加载，其 libc 依赖
   不能影响 App。抓包**只保留目标**：内核 cBPF 仅放行 IPv4 TCP 且源/目的端口为控制监听端口（由控制器发布，7000 或回退端口），
   IPv6 内核宽收、用户态解析扩展头后写盘前判定；其他流量只计数；VLAN 标记帧计为 UNSUPPORTED。**只保存到最后一个已识别报头末尾**；
   原始长度取 PACKET_AUXDATA tp_len（BPF 裁剪后 MSG_TRUNC 返回裁后长度，旧核与 WSL 5.15 原语一致），缺失时用 IP 声明长度并计数。
   写入为追加式编号段（新建 O_EXCL|O_NOFOLLOW、永不原地截断、超限 unlink 最旧），导出由新到旧逐段打开、只钉所需的有限段
   （≤ pinLimit，规划后立即关闭无用段），以同一描述符扫描与复制，轮转/保留不会混入新一圈；抓包预留 = 活动段 + 最坏钉住段，
   导出未关闭前不释放、不删除。内核丢包统计只在全部读取成功时报数值，否则 NOT_SAMPLED/ERROR/PARTIAL。helper 第一步即以 root 建 nonce 标记的 status.txt（fchown 给 App），
   各阶段失败写 stage/errno；App 只在看到本 nonce RUNNING 后视为运行，停止/失败时保留预留与目录直到 /proc 中不再有带该 nonce 的进程。
   故障包按时间窗导出（early：触发前 120 s；final：已保存最新包之后），超预算丢最旧并注明实际起点，缺口写 GAP。
6. **构建校验**：新增 `scripts/verify-geely-forensics-apk.py`（附自测），以基线 APK 对比既有全部 `.so` 和 `geely-usb/helper.dex`
   必须逐字节一致，只允许新增声明的 forensics 资产并单独校验（ELF 导出/导入/DT_NEEDED、helper dex 类集合）。既有校验脚本不修改、不放宽。
   原生库嵌入构建路径与 build-id，逐字节比较须在同一机器同一检出路径构建的基线与候选之间进行。
7. **启动顺序与前端**：代次成为 owner 时（或前一代仍在收尾时被 start）同步发布纯内存前端：StageRing、hub、看门狗与无锁有界事实队列
   （`ForensicsFront`）。业务线程只投递带生产者时刻的不可变事实，满即计数丢弃，从不进入与诊断共享的锁；代次 worker 是唯一消费者，
   记录器按事实原时刻建窗口与计时。前一代收尾期间建立的会话从第一次 read 起归新代次；新代次的磁盘 worker 在旧代次退出后启动。
   磁盘准备的第一步是把旧进程留下的未确认写者（helper 输出、抓包 run）作为 store 债务恢复（从不拒绝、计入配额与 floor），
   之后任何类别的新预留统一 fail closed。
8. **窗口完整性**：阶段环、采样与信号历史均报告窗口是否完整；被覆盖或早于记录开始的部分写为 WINDOW_GAP /
   WINDOW_BEFORE_RECORDING_START，不以较短窗口冒充完整。
9. **接线与门控**：仅 `RuntimeDiagnostics.enabled()` 且完整 H53 构建时由 Host `onCreate` 启动（进程级、幂等、在自身 worker 上初始化），
   Host 真正结束时停止；控制器连接诊断与 Wi-Fi 媒体守卫报告以非阻塞入队转发。不改变 CarPlay 业务、蓝牙路由、USB、热点、固件与认证。

## 后果

- 正面：故障前后窗口、阶段区分与 TCP/内核/包级证据在本地自动冻结，Mac/Windows/外网离线时照常工作；
  存储有统一硬上限与分区保护，不影响认证、用户数据与既有日志。
- 负面：新增常驻采样（约 1 Hz）、会话期 root 抓包进程与 flash 写入，CPU/写入量需实机测量；
  新增 native 组件需要独立门禁；root helper 依赖 OEM 桥，桥不可用时只能降级为应用层证据。
  抓包与内核栈等能力在本车尚未验证，可能为 DENIED/MISSING。

## 替代方案

- 仅靠 Mac/Windows 远程 logcat：链路不可靠、缓冲约 75 s，且看不到应用内阶段与 TCP/内核状态，不取。
- 只采应用元数据、不抓包：无法直接区分"报文未到 / 内核丢弃 / 驱动问题"，用户要求不得计划性缺包级证据，不取。
- 修改既有 `.so` 或放宽旧门禁以容纳新代码：违反硬约束，不取。
- 外部存储镜像：其他应用可读，违反隐私约束，不取。

## 撤销条件

实机验证表明采集影响 CarPlay 帧率/音频/触控超出预算，或 root helper/抓包引入稳定性风险且无法降级时，关闭对应层
（抓包 → helper → 应用层）并记录；仍不可接受则整体不合并本分支。

## 变更历史

- 2026-12-04：Claude 建立（Proposed），按 AUTHORIZATION.txt 修正方案中的预算、原日志与抓包报头要求。
- 2026-12-04：按 S1–S8 实现与各轮独立审查整改更新决策 3–8（既有生产者预算、helper 输出确认、进程级单飞、抓包细节、门禁、窗口完整性、接线）。
- 2026-12-05：按 S7 早审与 S8 启动竞态整改更新决策 5、7（仅目标/auxdata/不可变段/启动退出确认/独立 capture 库；内存先行发布）。候选身份 45/1.2.13-FORENSICS 见 docs/FORENSICS-45-20261205.md。
- 2026-12-05：按父会话对 902ae8f 的最终复审更新决策 5、7（有界钉住与预留、债务先于分配、无锁事实前端、排队代次即时前端、内核统计状态）。
- 2026-12-05：抓包 run 启动前持久化 claim，重启按 max(实际, claim) 恢复债务（缺失按协议上限）；新增 API18 DEX 引用检查脚本。

## 2026-12-09：外部报告与音频输出契约（S9）

状态：Proposed（实现与主机回归，等待本轮独立差异审查、Windows最终包和实车验收）。作者：Codex。日期/最后修改：2026-12-09。

上下文：原API18报告在共享根直接写入、同名截断；音频每setup有16MiB上限，但多个audioType、重建和跨session可累计。旧三流占位不能证明累计有界。

决策：ForensicsRuntime保留唯一Store；common内部ExternalDiagnosticOutputs用reserve(bytes, emptyList(), purpose, evictable=false)准入，外部路径不加入删除白名单。shared只声明AudioCaptureOutputProvider和java.io输出，不反向依赖common/Context，不回退直接FileOutputStream。Host创建MediaEngine时绑定当前runtime代次的provider；缺失、quiet、未就绪、停止、拒绝均只停止诊断采集，不影响音频。音频使用异步request/onReady，原磁盘worker的32容量队列拒绝溢出，SETUP/listen不等待；ready前包跳过并汇总计数，不缓冲且不承诺首包完整。手动报告只在后台线程有界等待2秒。

报告按完整UTF-8编码计数，音频每setup预留完整16MiB（含24字节header），按目标/Store较大块取整并另收文件/缺失目录余量。每次准入在runtime现有磁盘worker扫描；包回调只写已授予输出，不扫描/借新代额度。API18共享根DiPlay-诊断报告-*及私有/外部audio历史每次动态计费，包含partial和活跃文件；完整活跃承诺额外保留，允许保守双计。旧超限数据保留，新增长拒绝；扫描/块大小/空间未知、只读、卸载、链接路径拒绝。目标分区另扣完整外部承诺与生产者promise，不用/data富余替代外部空间。

所有写/flush/close/revoke通过同一writer monitor；最终buffer由common拥有；沿原音频flush/close语义，不新增物理fd.sync。stop先关闭准入，worker收尾关闭writer；关闭/flush不确认时保留全额债务和旧generation，后继磁盘owner不启动。阻塞关闭不在UI/OWNER_LOCK内。报告或音频失败后新建partial保留、持续只读计费；唯一createNewFile重试保护原名，不truncate/delete已有文件。

后果：正面是两个旁路统一归属、跨session受相同预算控制、旧证据保留；负面是保守双计可能提前拒绝，报告2秒worker等待可能失败、音频异步准入可能遗漏ready前诊断包，关闭失败可能持续阻断取证直到进程结束。API29 MediaStore/任意SAF沿用现行为，明确不在本次API18已知路径保证内。文件系统按长度/块/目录模型计费，非实测st_blocks；不保证其他App/系统写盘，也不声称java.io检查能抵抗外进程恶意替换父目录的竞态。

替代方案：独立目录cap/第二Store不能给统一并发保证；把整个audio目录作ownedPaths会隐藏旧actual且扩大删除权限；只保留三流占位遗漏audioType和setup重建；先释放再flush或超时交接会产生无主晚写，均不采用。迁移旧数据/删历史违反本次保留约束，不采用。

撤销条件：若独立审查发现旁路、未确认关闭交接、历史漏计或预算算术问题，阻断分发并先保持fail-closed；不通过恢复无界输出规避问题。实际路径在H53不可写/链接被拒绝时仅关闭该诊断入口，保留音频并记录具体原因，另行基于现场证据评估。

变更历史：2026-12-09新增S9共享小契约及历史/空间/代次门，更新决策3的旧音频例外。主机结果见唯一任务90-evidence，实车指标不外推。
