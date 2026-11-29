# ADR-0015：投屏主机即持久 home 外壳（右卡就地连接）

- 状态：Accepted（实现进行中；真机验收待定）
- 日期：2026-11-29
- 作者：Claude（zyx Mac，离线）
- 关联：取代/细化 ADR-0014 的揭示闸门在单 Activity 下的落地；[[ADR-0014-single-window-video-reveal-gate]]

## 上下文
用户红线验收：点击“打开连接”只更新**既有右侧连接卡**（准备/进度/解锁/错误/取消/重试），**home 原地不变**（左 USB/WiFi 栏、顶部 DiPlay/连接/设置导航、原车状态/空调/导航栏位置尺寸可见性不变），**无页面跳转、无早全屏**；**只有当前会话真正提交一帧可用 MAIN 视频后**才进入 CarPlay 全屏。version 38 失败：`DiPlayActivity.connect→openProjection` 无条件 `startActivity(CarPlayHostActivity)`，主机 `onCreate` 即 `applyFullscreenMode()`（SDK18 无条件全屏隐原车栏）——连接阶段就成了另一个全屏 Activity。

关键约束：解码必须有 Surface（`AndroidMediaSink.configureDecoder` 无表面即返回、`feed` 丢 no_surface）；API18 无 `MediaCodec.setOutputSurface`（API23+），**换输出表面需重建解码器**。banned：透明 Activity、假延时、离屏无表面解码。

## 决策
**由投屏主机 `CarPlayHostActivity` 充当从启动起就持久的 home 外壳**（launcher + boot 目标），控制器/真实 Surface 所有权**保留在主机**，就绪才全屏揭示。理由：主机已拥有唯一 `TextureView`（既解码又全屏揭示），**同一 Surface 解码→揭示，无跨 Activity 表面交接**（Option 1 让 home 拥有 Surface 再交接主机，在 API18 需在就绪点重建解码器、出现黑屏与 epoch 复位，表面/帧生命周期更脆弱，故不取）。主机已含 home 外壳要件：`diPlayPageHeader`（顶部导航）、`DiPlayTransportRail`（左栏）、右卡 `DiPlayConnectionView`、连接状态机、设置/切换手机动作、会话所有权与代次失效。

落地：
- 主机新增 **idle/home 态**：由 launcher/boot 新鲜启动（无 USB 挂载、无连接 intent、无既有会话）时**不自动连接**，渲染 idle home（右卡显示“打开连接/选择 iPhone”，原车栏可见——见 `CarPlayWindowChrome` 就绪闸门）。
- “打开连接”在主机内触发既有连接路径（`requestStartupPrerequisites→maybeStartCarPlay→startCarPlay`），右卡就地走连接/解锁/失败/重试，**不启动新 Activity**。
- 揭示仅在 `sink.mainVideoReady()`（当前主流真帧）时全屏/隐原车栏（ADR-0014 + `CarPlayWindowChrome`）；设置打开/后台不揭示。
- home 内返回用 `showHostHome()`（回 idle，不启动新 Activity）替代原先回 `DiPlayActivity` 的 `showDiPlayHome()`（取消/断开返回）。
- launcher + `BootReceiver` 指向主机。

## 所有权边界变更
- 之前：`DiPlayActivity`=launcher/home/设置；`CarPlayHostActivity`=投屏。
- 之后：`CarPlayHostActivity`=持久 home 外壳 + 投屏（单一会话所有者不变，`CarPlayBackgroundSession`/`restartGeneration`）。
- 保留 ADR-0014 sink per-epoch 就绪与会话级 `DeferredReentry` 语义（设置打开延迟进入、后台不抢前台、手动 home 留 home、替换会话/旧解码器迟到就绪忽略）。

## 分阶段（诚实）
1. 本轮：主机 idle home + 就地“打开连接” + home 内返回 + launcher/boot 切换 + 就绪揭示（已有 chrome 闸门）+ 离线主机边界测试。
2. 后续：主机内设置/选机/热点设置/关于 的就地化（主机 `buildSettingsMenu` 目前休眠、`settingsMenu` 未装配；设置现仍路由 `DiPlayActivity`，作为设置子页，已记为分阶段）；back-while-connected 的会话保留与就绪延迟在主机内的完整落地。

## 边界与限制
- `render=true`=提交至表面，非 SurfaceFlinger `actualPresentTime`（API18 无）。
- SDK29 Robolectric 不能证明 SDK18 物理原车栏显隐、USB 挂载/boot/VPN 同意/首帧时序——这些**必须真机验收**（协调者）；离线仅证明 UI 边界契约（idle home、就地连接无早 startActivity、就绪一次揭示、同根/同右卡实例、原车栏策略决策）。
- 不改 native16 字节门/USB Host+SDP/NCM/charge-guard/音频23+11/no-duck/HUD；无新依赖。
