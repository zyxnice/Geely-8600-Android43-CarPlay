# ADR-0014：单主窗口下投屏揭示以“首个实际渲染帧”为闸门

- 状态为 Proposed
- 日期为 2026-11-29
- 作者为 Claude（zyx Mac）
- 最后修改为 2026-11-29

## 上下文

交互原型（DiPlay-Single-Window-Prototype.html，A 布局）要求：点击“连接”后，连接准备/发现/配对/等待解锁/权限返回/控制与网络准备/失败与重试都留在同一主界面；**只有连接成功且画面就绪后才进入 CarPlay**。

既有实现中，`CarPlayHostActivity` 已在其投屏 `TextureView` 之上渲染一个复用 DiPlay A 布局的连接遮罩（`DiPlayTransportRail` 左栏 + 右状态卡 + 重试/设置/Wi‑Fi 恢复按钮；设置经 `openSettingsMenu()=showDiPlayHome("settings")` 回到主界面）。但**揭示投屏（隐藏遮罩）的判据是“屏幕流 active”**：`updateDebugOverlays` 旧式 `videoActive = activeScreenStreamTypes…`。而 `CarPlayMediaEngine.startScreenStream` 在建流末尾、任何帧到达前即调用 `sink.onScreenStreamActive(type,true)`（流生命周期通知），故遮罩会在**无可用画面时提前隐藏**，呈现空投屏/等待观感。

解码依赖输出表面：`AndroidMediaSink.VideoDecoder.feed` 在 `outputSurface==null` 时丢帧（`no_surface`），`configureDecoder` 无表面直接返回；故“画面就绪”无法离屏达成，必须有 host 的已接入 TextureView。此即采用“home 遮罩覆盖投屏 TextureView、就绪后揭示”的单 Activity/单控制器/单表面方案的原因（非新造第二套栈或 headless 服务）。

## 决策

将投屏揭示（隐藏 home 连接遮罩）的判据由“屏幕流 active”改为**当前会话的首个实际渲染主屏帧**：
- `AndroidMediaSink` 的 `mainScreenSubmittedFrames` 仅在主屏解码器 `MediaCodec.releaseOutputBuffer(render=true)` 时自增；新增一次性回调 `onMainVideoRendered`（0→1 跃迁时触发，解码线程），host 以 generation 守卫 `post` 一次 `updateDebugOverlays`。
- 新增纯函数 `CarPlayVideoReveal.shouldRevealVideo(wide, mainStreamActive, anyStreamActive, mainFramesRendered)`：当且仅当流条件成立**且** `mainFramesRendered>0` 时揭示。该条件**严格强于**原“流 active”，绝不早于原行为，仅在首个可用帧后才揭示。
- `updateDebugOverlays` 读取当前 `sink?.mainScreenSubmittedFrameCount()` 判定，天然限定于当前会话；旧代次解码器的迟到帧经 `restartGeneration==controllerGeneration` 守卫拒绝，不揭示新会话。

闸门位于 host 的 `updateDebugOverlays`，故 DiPlay `connect/openProjection`、`selectTransport` 重入、手机选择、以及 `AndroidManifest` 的 `USB_DEVICE_ATTACHED` 等**所有入口**都在首个真实帧前显示同一 home 遮罩，统一生效，无需改 manifest 或逐入口。

**就绪语义与证据边界（诚实）**：“渲染”= 解码器以 `render=true` 释放输出缓冲交由合成，**非** RunningControl、**非**屏幕流 active、**非**解码提交、**非**计时器。API18 无 SurfaceFlinger `actualPresentTime`，故这是“已交表面合成”，非逐像素 present 证明。

## 后果

- 连接全程显示 home 一致遮罩，仅在真实可用帧后进入 CarPlay；无提前空投屏。覆盖所有启动入口。
- 不改 transport/audio/USB/角色/API18 行为；仅新增一个 sink 回调、一个纯函数与遮罩判据，`videoQueue`/解码/音频路径不变。
- 边界：实际帧回调的触发需真机/模拟器解码（MediaCodec），主机单元测试覆盖纯判据与负例（流 active 无帧、config-only、流掉线有旧帧、宽屏需主屏流），不覆盖真实 MediaCodec 渲染（车辆/模拟器缺口）。若某会话长时间无首帧（异常），遮罩保持——这是正确的“未就绪”表现，恢复/重试/取消仍可用，不构成死锁（表面已接入、正常帧流会很快自增）。

## 替代方案

- 以屏幕流 active 或 RunningControl 揭示：被否，二者均不代表可用画面（原缺陷）。
- 计时器/假状态揭示：被否，违背诚实就绪。
- 新建 coordinator/headless 服务在主窗口离屏解码：被否，解码需表面，离屏不可行且属过度抽象。
- config+keyframe 握手闸门（无需渲染先于进入时）：备选；因真实渲染可先于进入（host 前台持表面），优先采用实际渲染首帧，语义更强更诚实。

## 撤销条件

实车/模拟器验证若显示首渲染帧回调不可靠或导致可感知进入延迟，则回到 config+usable-keyframe 握手闸门（诚实标注编码帧语义），仍不得退回流-active-only。本 ADR 为 Proposed，静态与主机测试不等于实车 CarPlay 验收。
