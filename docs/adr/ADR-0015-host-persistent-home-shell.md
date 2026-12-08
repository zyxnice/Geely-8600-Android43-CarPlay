# ADR-0015：投屏主机即持久 home 外壳（右卡就地连接）

- 状态：Accepted（43首页布局已验收；44启动自动连接需单独实车验证）
- 日期：2026-11-29
- 作者：Claude（zyx Mac）、Codex（Windows 独立复核）
- 最后修改：2026-12-09
- 关联：取代/细化 ADR-0014 的揭示闸门在单 Activity 下的落地；[[ADR-0014-single-window-video-reveal-gate]]

## 上下文
用户红线验收：点击“打开连接”只更新**既有右侧连接卡**（准备/进度/解锁/错误/取消/重试），**home 原地不变**（左 USB/WiFi 栏、顶部 DiPlay/连接/设置导航、原车状态/空调/导航栏位置尺寸可见性不变），**无页面跳转、无早全屏**；**只有当前会话真正提交一帧可用 MAIN 视频后**才进入 CarPlay 全屏。version 38 失败：`DiPlayActivity.connect→openProjection` 无条件 `startActivity(CarPlayHostActivity)`，主机 `onCreate` 即 `applyFullscreenMode()`（SDK18 无条件全屏隐原车栏）——连接阶段就成了另一个全屏 Activity。

关键约束：解码必须有 Surface（`AndroidMediaSink.configureDecoder` 无表面即返回、`feed` 丢 no_surface）；API18 无 `MediaCodec.setOutputSurface`（API23+），**换输出表面需重建解码器**。banned：透明 Activity、假延时、离屏无表面解码。

## 决策
**由投屏主机 `CarPlayHostActivity` 充当从启动起就持久的 home 外壳**（launcher + boot 目标），控制器/真实 Surface 所有权**保留在主机**，就绪才全屏揭示。理由：主机已拥有唯一 `TextureView`（既解码又全屏揭示），**同一 Surface 解码→揭示，无跨 Activity 表面交接**（Option 1 让 home 拥有 Surface 再交接主机，在 API18 需在就绪点重建解码器、出现黑屏与 epoch 复位，表面/帧生命周期更脆弱，故不取）。主机已含 home 外壳要件：`diPlayPageHeader`（顶部导航）、`DiPlayTransportRail`（左栏）、右卡 `DiPlayConnectionView`、连接状态机、设置/切换手机动作、会话所有权与代次失效。

落地：
- 主机新增 **idle/home 态**：由 launcher/boot 新鲜启动时，沿用原有“打开DiPlay自动连接”偏好；开启且有适用的已选无线手机时，使用保存的连接方式在原位发起连接；保存为USB时不要求蓝牙选机。关闭或未选手机/蓝牙后端不匹配时渲染idle home。自动发起连接不等于提前揭示，原车栏与右卡仍保留到当前MAIN真帧就绪。
- “打开连接”在主机内触发既有连接路径（`requestStartupPrerequisites→maybeStartCarPlay→startCarPlay`），右卡就地走连接/解锁/失败/重试，**不启动新 Activity**。
- 揭示仅在 `sink.mainVideoReady()`（当前主流真帧）时全屏/隐原车栏（ADR-0014 + `CarPlayWindowChrome`）；设置打开/后台不揭示。
- home 内返回用 `showHostHome()`（回 idle，不启动新 Activity）替代原先回 `DiPlayActivity` 的 `showDiPlayHome()`（取消/断开返回）。
- launcher + `BootReceiver` 指向主机。

## 所有权边界变更
- 之前：`DiPlayActivity`=launcher/home/设置；`CarPlayHostActivity`=投屏。
- 之后：`CarPlayHostActivity`=持久 home 外壳 + 投屏（单一会话所有者不变，`CarPlayBackgroundSession`/`restartGeneration`）。
- 保留 ADR-0014 sink per-epoch 就绪与会话级 `DeferredReentry` 语义（设置打开延迟进入、后台不抢前台、手动 home 留 home、替换会话/旧解码器迟到就绪忽略）。

## 主流程与次页边界
- 连接准备、解锁等待、失败、重试、取消、已配对手机选择均更新持久首页的右卡。选机沿用 OEM/Android 已配对列表与原有持久化、权限和配对入口，不重新创建首页。
- 用户主动打开的设置保留成熟 `DiPlayActivity` 次页，返回键或连接标签直接结束次页、恢复原 Host；不为了连接原位更新复活休眠的旧设置菜单。进入设置即暂停投屏揭示，并绑定当前会话标识；设置中更换会话后不自动进入另一个会话。
- 揭示由当前 MAIN 真帧、前台 resumed、非手动留首页、非 idle、无选机/设置遮挡共同决定；面板与原车栏使用同一政策。
- 普通取消/断开仅关闭会话，等待旧控制器确认排空后释放 owner，保留首页、Surface 容器和工作线程；排空失败继续阻止新 USB owner。退出应用与切换需重建的传输仍使用终态 shutdown。

## 后果与替代方案
- 正面：准备阶段不再切换 Activity，也不在首帧揭示时更换解码 Surface；主连接操作保持同一首页。
- 负面：Host 同时负责首页与投屏，必须回归 idle、手动首页、普通断开复用与终态退出的区别。
- 不选方案：把控制器迁入旧首页再交接 Surface，需要迁移 USB/VPN/音频/HUD 归属，并在 API18 重建解码器；仅让两个 Activity 使用相似组件无法满足原位更新。
- 撤销条件：若实车证明持久 Host 无法保持原车窗口或单一会话所有权，停止该候选交付并恢复已归档基线；不放宽 native/签名/API18 门禁。

## 变更历史
- 2026-11-29：Claude 实现持久 Host 入口与初始揭示政策；Codex 独立复现后补齐前后台政策、右卡内选机、设置返回和普通会话关闭复用。物理验证仍单列待办。

## 边界与限制
- `render=true`=提交至表面，非 SurfaceFlinger `actualPresentTime`（API18 无）。
- SDK29 Robolectric 不能证明 SDK18 物理原车栏显隐、USB 挂载/boot/VPN 同意/首帧时序——这些**必须真机验收**（协调者）；离线仅证明 UI 边界契约（idle home、就地连接无早 startActivity、就绪一次揭示、同根/同右卡实例、原车栏策略决策）。
- 不改 native16 字节门/USB Host+SDP/NCM/charge-guard/音频23+11/no-duck/HUD；无新依赖。

- 2026-12-01：用户反馈43开机只打开APP、要求自动连接上次的CarPlay。修复Host遗漏的既有auto_connect偏好读取；BootReceiver标记启动请求以支持已有Host，用户取消/明确连接后持久化消费状态，重复开机请求、普通resume与配置重建不再强制拉起。已选手机与连接方式仍由既有DiPlayPreferences/AirPlayPersistence持有，不另建目标来源。无有效无线选机记录时不自动选陌生手机。

## 2026-12-09 补充：不完整清理的恢复出口

作者：Codex（海外 Mac 指定工作树，SSH接续）；状态：Accepted（实现契约，实车待验收）。

上下文：原有清理失败继续关门是正确行为，但只保留spinner和无效取消，进程级stop等待者没有结果。Activity重建也无法释放实际旧资源。

决策：CarPlayBackgroundSession保留唯一owner与PendingClose，记录原controller/transport、正在清理或已暂停阶段，当前Host只观察/渲染它。stop完成携带Boolean；false必须结束等待且不得执行切换/新连接等成功续程。资源确认只认可Controller既有完整teardownSucceeded，不能用晚executor.isTerminated推翻旧失败。清理中四秒初始观察有界，失败后主操作检查、次操作退出；检查只读awaitClosed(0)，旧完整清理后来成功时回idle，不复活失败续程。退出终止DiPlay进程，需从桌面重开，不自动重启车机或宣称资源已释放。

后果：正面是保留fail-closed同时提供可达出口，状态跨Host重建；代价是全局门需维持owner与当前观察者隔离。executor已被判超时的场景仍可能只能退出，因为晚资源归属未有新的充分关闭证明。

替代方案：清理失败直接开门有双owner风险；反复读晚isTerminated缺资源关闭证据；改动USB资源发布/回收架构需要独立切片，不在本轮强推；承诺自动拉起缺可靠机制，均不采用。

撤销条件：若独立回归发现未确认旧owner时可启动新连接，阻断分发并撤销相关候选，继续保守门；若实车退出/重开无效，保留证据另行评估资源所有权，不能弱化门。

变更历史：2026-12-09新增本条。Gate1 v3设计独立通过，主机功能/UI与实车验收各自报告，不外推。


2026-12-09质量复核补正：初始关闭超时的失败批次，先在原PendingClose内设BLOCKED，再false完成原stop等待者/直接completion，最后通知observer。否则资源在超时与UI派发之间完整成功时，observer同步recheck可能抢先发true并复活旧意图。三条真实Host入口及失败callback重入stop均有回归；晚成功只解除阻断回idle，不自动重连。此补正不改变Controller最终false/执行器超时门。
