# ADR-0014：单主窗口下投屏揭示以“首个实际渲染帧”为闸门

- 状态为 Proposed
- 日期为 2026-11-29
- 作者为 Claude（zyx Mac）
- 最后修改为 2026-11-29

## 上下文

交互原型（DiPlay-Single-Window-Prototype.html，A 布局）要求：点击“连接”后，连接准备/发现/配对/等待解锁/权限返回/控制与网络准备/失败与重试都留在同一主界面；**只有连接成功且画面就绪后才进入 CarPlay**。

既有实现中，`CarPlayHostActivity` 已在其投屏 `TextureView` 之上渲染一个复用 DiPlay A 布局的连接遮罩（`DiPlayTransportRail` 左栏 + 右状态卡 + 重试/设置/Wi‑Fi 恢复按钮；设置经 `openSettingsMenu()=showDiPlayHome("settings")` 回到主界面）。但**揭示投屏（隐藏遮罩）的判据是“屏幕流 active”**：`updateDebugOverlays` 旧式 `videoActive = activeScreenStreamTypes…`。而 `CarPlayMediaEngine.startScreenStream` 在建流末尾、任何帧到达前即调用 `sink.onScreenStreamActive(type,true)`（流生命周期通知），故遮罩会在**无可用画面时提前隐藏**，呈现空投屏/等待观感。

解码依赖输出表面：`AndroidMediaSink.VideoDecoder.feed` 在 `outputSurface==null` 时丢帧（`no_surface`），`configureDecoder` 无表面直接返回；故“画面就绪”无法离屏达成，必须有 host 的已接入 TextureView。因此沿用既有宿主 Activity、控制器与投屏表面，在宿主内以共享首页组件覆盖 TextureView、就绪后揭示。设置及选机仍复用既有 DiPlayActivity；实现并未把所有功能合并为同一个 Android Activity，也未另建连接栈或 headless 服务。

## 决策

将投屏揭示（隐藏 home 连接遮罩）的判据由“屏幕流 active”改为**当前会话的首个实际渲染主屏帧**；该就绪状态由 **sink 自身拥有（per‑epoch）**，与累计诊断计数分离：

- **readiness 归 sink（`AndroidMediaSink`）**：新增 `mainVideoReady()` 与可重定向监听器 `onMainVideoRendered`/`setMainVideoReadyListener`。内部以 `mainStreamEpoch` 为准：`onScreenStreamActive(主屏,·)` 在**每次主屏流建立/结束**（含旧流关闭未发 `active=false` 的替换建流）都 `mainStreamEpoch++`，清空就绪；建流（`active=true`）同时**丢弃旧主屏解码器**，使替换流以新配置重建一个绑定新 epoch 的解码器。主屏解码器在每个真实渲染帧回调时携带其创建时的 epoch，`notifyMainPictureRendered(epoch)` 仅在 `epoch==mainStreamEpoch` 时（每 epoch 一次）置就绪并通知——**被取代（旧 epoch）解码器的迟到帧被拒绝**。
- **累计诊断不变**：`mainScreenSubmittedFrames` 仍只在主屏 `releaseOutputBuffer(render=true)` 自增，语义不变（`WirelessDisconnectReport` 继续使用），**不**随就绪 epoch 重置。
- **host 读 sink 就绪**：`updateDebugOverlays` 结合主屏流 active 与 `sink?.mainVideoReady() == true` 决定揭示，限定于当前会话当前主屏流；`onMainVideoRendered` 回调经 `restartGeneration==controllerGeneration` + `isFinishing/isDestroyed` 守卫 `post`；Activity 采纳既有会话时经 `setMainVideoReadyListener` 把监听重定向到新宿主，不捕获已销毁的旧宿主。

闸门位于 host 的 `updateDebugOverlays`，故 DiPlay `connect/openProjection`、`selectTransport` 重入、手机选择、以及 `AndroidManifest` 的 `USB_DEVICE_ATTACHED` 等**所有入口**都在首个真实帧前显示同一 home 遮罩，统一生效，无需改 manifest 或逐入口。

### 设置/选机打开时的延迟进入（deferred reentry）

就绪若发生在设置或选机遮罩打开期间，不打断用户：等遮罩关闭后再**恰好进入一次**。该策略抽成纯函数 `DeferredReentry.decide(liveSession, overlayOpen, armed, videoReady, resumed, armedSessionStillCurrent)→{ARM,DISARM,ENTER,NONE}`，由 `DiPlayActivity.updateDeferredCarPlayReentry()`（`refreshStatus` 内）应用：

- 遮罩打开且有活动会话→ARM，并记录**武装所属的会话 token**（`CarPlayBackgroundSession.sessionToken()`，`store()` 时自增）。
- 会话停止/不存在→DISARM；会话被替换（当前 token≠武装 token）→DISARM，旧挂起请求不得进入新会话。
- 遮罩关闭 + 已武装 + 当前会话就绪 + **Activity 处于前台（resumed）**→ENTER 一次（随即清武装）；后台/暂停的 home**不抢前台**。
- 未武装（用户显式回到 home）即 NONE，不自动进入；`onNewIntent`（显式导航，如手动回 home）亦清武装，使旧设置请求失效。

### 切换手机入口（switch‑phone）

连接遮罩在无线态提供“切换手机”；点击经 `showDiPlayHome(choosePhone=true)` 以 `EXTRA_CHOOSE_PHONE` 路由回 home，`DiPlayActivity.onResume` 消费该一次性 extra 并打开真实选机器（同窗内叠层），即便传输未变也生效；消费后移除 extra，后续 resume 不重复打开。

**就绪语义与证据边界（诚实）**：“渲染”= 解码器以 `render=true` 释放输出缓冲**提交**至表面交由合成，**非** RunningControl、**非**屏幕流 active、**非**解码提交、**非**计时器、**非**累计计数。API18 无 SurfaceFlinger `actualPresentTime`，故这是“已提交至表面”，**非** `actualPresentTime`/逐像素 present 证明。

## 后果

- 连接全程显示 home 一致遮罩，仅在真实可用帧后进入 CarPlay；无提前空投屏。覆盖所有启动入口。
- **会话所有者/生命周期契约（本 ADR 的持久变更）**：`CarPlayBackgroundSession` 仍是唯一会话所有者；新增 `sessionToken()`（`store()` 自增、无会话为 0）作为会话身份，供 home 侧判定“武装所属会话是否仍为当前会话”。就绪判定从 host 字段迁至 sink 自身（per‑epoch），`videoReady()` 经 sink 暴露给 home 侧延迟进入决策。
- 保留 transport、音频路由、USB 角色保护和 API18 兼容；新增 sink 的 per‑epoch 就绪与可重定向监听、`DeferredReentry` 决策、会话 token 与遮罩判据。主屏视频流替换时会关闭旧解码器并为新流重建，隔离迟到输出；不改变编解码算法、`videoQueue` 参数或音频缓冲，累计诊断计数语义保持不变。
- 边界：实际帧回调的触发需真机/模拟器解码（MediaCodec）。主机单元测试覆盖：sink per‑epoch 就绪与负例（`PmMainVideoReadinessRegressionTest`：无 inactive 的替换建流须接受其自身渲染帧、被取代解码器迟到帧不就绪、config‑only 不就绪、替换流再次通知但不重置诊断计数、ALT 不触发主就绪）、延迟进入决策表（`DeferredReentryTest`/`PmDeferredNavigationRegressionTest`：就绪遇设置打开仅武装、关闭后进入一次、暂停不抢前台、替换会话/显式回 home 失效）、切换手机端到端（`SingleWindowConnectingTest` host 端发 `EXTRA_CHOOSE_PHONE` + `DiPlayStartupTest` home 端消费并开选机、一次性）。**不覆盖**真实 MediaCodec 渲染/首帧与车辆验收（车辆/模拟器缺口）。若某会话长时间无首帧（异常），遮罩保持——正确的“未就绪”表现，恢复/重试/取消仍可用，不构成死锁（表面已接入、正常帧流会很快就绪）。

## 替代方案

- 以屏幕流 active 或 RunningControl 揭示：被否，二者均不代表可用画面（原缺陷）。
- 计时器/假状态揭示：被否，违背诚实就绪。
- 新建 coordinator/headless 服务在主窗口离屏解码：被否，解码需表面，离屏不可行且属过度抽象。
- config+keyframe 握手闸门（无需渲染先于进入时）：备选；因真实渲染可先于进入（host 前台持表面），优先采用实际渲染首帧，语义更强更诚实。

## 撤销条件

实车/模拟器验证若显示首渲染帧回调不可靠或导致可感知进入延迟，则回到 config+usable-keyframe 握手闸门（诚实标注编码帧语义），仍不得退回流-active-only。本 ADR 为 Proposed，静态与主机测试不等于实车 CarPlay 验收。


## 变更历史

- 2026-11-29：建立单主界面方案；项目经理审阅否决 stream-active、累计帧计数及重复就绪状态作为放行依据，改由 sink 维护当前主屏 epoch；补齐替换流隔离、设置延迟进入与手机选择路由，并保留有效回归用例。
- 2026-11-29：项目经理独立验证后补齐本记录，澄清仍复用两个既有 Activity、视频流替换涉及解码器生命周期，实车验收继续待定。
