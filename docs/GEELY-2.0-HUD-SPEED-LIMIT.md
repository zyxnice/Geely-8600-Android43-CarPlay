# DiPlay 2.0 · 星越 HUD 导航限速

2026-12-13 · 2019 款星越 8600 · C3ALFUS · 固件 `06.03.08600.H53.00060`

本次从 `c1d9b62`（1.2.1.61）分出 `feat/geely-2.0`。首个车测包为 **2.0.0.64**，未合并并行 1.3.x 的开机热点改动。沿用普通 CarPlay 和 H.264，不依赖 H.265。

## 结论

车主确认 HUD 能显示限速，且有时与道路实际情况不符。原厂能融合导航信息。现有 DiPlay 尚未取得可验证的当前道路限速值，直接在现有导航广播中追加 `LIMITED_SPEED` 也没有找到能更新 HUD 限速图标的代码路径。64 仅在导航接收端增加字段观测，保留原厂限速、警告与既有 HUD 导航输出。尚无本版本实车证据。

## 车测方法

1. 停车核对车型、固件、签名及实装版本后，保留数据升级到 2.0.0.64。构建号 64 高于 62、63，仍需验证早期候选时先完成低版本测试。不要卸载清数据。后续切换到另一支时需使用同签且构建号更高的包。
2. 按平时方式连接 CarPlay，打开常用导航应用，开始路线引导。采集自动启用，无需在设置中切换 HUD。若有同乘人员，可请其记下大致时刻、地图限速变化、HUD 和仪表各自显示的值，以及是否临近电子眼。驾驶员无需操作或记录。
3. 停车后在手机导航应用中结束路线，保持 CarPlay 连接约 5 秒。打开 DiPlay 的「设置 → 高级与诊断 → 诊断 → 保存诊断报告」。Android 4.3 默认保存到 `/sdcard` 下的 `DiPlay-诊断报告-*.txt`，以保存成功提示为准。尽快导出，短时强退、断电或日志轮转可能丢失末段数据。报告中原有的其他日志可能含路名等隐私信息，仅在本地检查。
4. 从报告筛选 `GEELY_NAV_FIELDS` 行，配合 iPhone 上的地图应用名称、iOS 版本和观察时刻分析。只有 `event=ready` 表示采集已启动，没有拿到有效样本。若连该标记都没有，核对实装构建、板号、固件、会话和报告时间范围。

## 采集内容与限制

[采集器](../shared/src/main/java/com/shilapi/xcertplay/hud/GeelyNavigationFields.kt) 复用导航后台线程、诊断开关及异步轮转日志。仅对已匹配的 H53 车测环境开启，不改变订阅、不采集屏幕。新增摘要不复制原始报文、路名、坐标、设备或账号信息。已有诊断日志的记录语义保持不变。

- `msg=5201` 为路线更新，`msg=5202` 为转向更新。用 `startNs`、`channel` 区分连接，用 `seq` 区分约两秒的采集窗口，用 `part` 检查同一消息类型的分页完整性。计数在每页重复，不要累加。首次出现的暂停、通道更换、路线清除或关闭会提前结算未输出的窗口。
- `fromMs`、`toMs` 以及 `@` 后的数值均为相对本通道开始的毫秒数，使用接收时刻。日志行左侧是输出时刻。某次变化对应的大致时刻可由该窗口日志时间减去窗口延迟估算，不能作为精确的 HUD 显示时间。
- 合成示例 `31/2=40@100>60@1200#3~1` 表示十进制字段 31、长度 2 字节，三次出现，窗口内变化一次。样例字段没有协议含义。仅把尚未解析、长度为 1、2 或 4 字节、按无符号大端读取在 0–255 内的值记为候选。问号表示后续值超出候选范围，不能按解除限速理解。其余字段仅记编号、长度与次数。不能由未出现候选推断手机没有发送限速。
- 每类消息每个窗口最多 32 种编号和长度组合。超额出现次数记入 `omitted`。数值历史保留首次候选和最多三次变化，变化总次数仍计入 `~`。整帧格式异常时只增加 `malformed`，不采纳任何部分字段。

## 原厂显示与数据来源

[吉利星越手册的 HUD 图示](https://gtis.geely.com/gum/manual/html/DNL05-DNL05/topics/T01049400.html)分别列出导航、车速和限速。H53 随车手册 `system/app/KC2_UserManual.apk` 内的 `assets/speed_reminder.txt` 第 20–32 行说明，速度限制提醒系统（SLIF）结合前方摄像头识别结果与导航信息，向仪表及 HUD 提供提醒。手册分别说明经过道路限速标志后的显示和接近电子眼时的提前提醒。

手册描述的是原厂配置。[既往车测记录](GEELY-8600-HUD.md)显示车主曾卸载原车高德。当前是否仍有导航数据参与融合、多个来源冲突时谁优先，以及具体误识别原因均未实测。

## 从手机到 HUD 的核查

| 环节 | 直接证据 | 结论 |
| --- | --- | --- |
| iPhone | [Apple WWDC23](https://developer.apple.com/videos/play/wwdc2023/10150/) 分别介绍导航画面中的限速标志和 HUD 使用的 iAP2 导航数据。[Iap2RouteState](../shared/src/main/java/com/shilapi/xcertplay/hud/Iap2RouteState.kt) 解析路线与转向更新，跳过未识别字段。 | 手机能显示限速图标，仍需确认实际导航应用和 iOS 是否另外发送数值、单位和失效状态。 |
| DiPlay | [GeelyNavigationFrame](../shared/src/main/java/com/shilapi/xcertplay/hud/GeelyNavigationFrame.kt) 提供图标、环岛出口、路口距离、路名及可选剩余里程和时间。[GeelyHudTrialOutput](../shared/src/main/java/com/shilapi/xcertplay/hud/GeelyHudTrialOutput.kt) 定向发送给原厂 AutoNaviReceiver。 | 当前没有道路限速字段。 |
| 原厂 HUD | `KC2_extraservice.odex` 的 `AutoNaviReceiver.onReceive` 在 10001 分支读取 `LIMITED_SPEED`，经 `b/a.l(int)` 写入字段 `u`。该字段仅见初始化和赋值。`AutoNaviRpc.setHud_NL` 调用 `setMMI_RoadCameraLimitSpeed` 的值来自 `CAMERA_SPEED`，经字段 `k` 和 `j()` 传递。 | 直接追加道路限速字段缺少下游消费证据。电子眼限速和本车速度均不能代替当前道路限速。 |
| 原厂高德 | `KC2_Navi.odex` 的 `onUpdateElecCarmeraInfo` 和 `onUpdateCameraInfo` 对应原厂服务 `iSetterInt` 到 `setLimitSpeed` 的分支。 | 这条路径处理电子眼信息，方法名不足以证明能设置道路限速。 |
| 原厂仪表 | `KC2_IPKServer.odex` 的 `NaviPresenter$NaviReceiver` 另行接收 `LIMITED_SPEED`，并在导航消息 `NaviDataNotify` 中编码为 `limitedspeed`。 | 值得继续追踪接收端。现有定向 HUD 广播不直接发给该接收器，尚未证明仪表会转发给 HUD。 |

## 仪表到 HUD 的证据边界

对照 H53 OTA 的 `KC2_IPKServer.odex` 与历史实车 `ro.product.device=NL5QJ`，仪表服务对含 NL 的机型选择网络分支。下列路径相对原厂程序包 `com.neusoft.shockwave.instrumentserver.specific`。

1. `navi.NaviPresenter` 注册原厂导航广播。其 `NaviReceiver` 收到 10001 帧后，把 `LIMITED_SPEED` 写入导航缓存。后续帧缺少该值时写入 -1。导航或模拟导航启动后可以推送，仪表也能通过 `NaviDataReq` 查询缓存。查询返回值可能已过期。
2. `navi.e` 调用 `navi.c` 组装 JSON，保留整数 `limitedspeed`。其中 `NaviDataNotify` 是消息里的 URI 标识。生成消息日志早于发送条件检查，仅看到打印无法确认送达。
3. `d.a` 检查连接与处理线程，交给 `e.b` 写入已连接的 TCP 客户端。`e.c` 监听地址与 12 月 10 日 H53 历史记录里的 `usb0` 地址一致。两次同日套接字快照都能对应到监听和已建立的连接。快照没有导航消息内容，不能据此判断当时是否发送了限速。
4. H53 车机镜像中未定位到对端解析 `NaviDataNotify` 的代码，本地未找到匹配的独立仪表系统镜像。仪表、HUD 和 SLIF 之间是否传递此字段、怎样处理失效和来源冲突，仍需要仪表端固件、厂商说明或同步实车证据。64 只观测手机输入，不改仪表通讯。

## 后续验证

1. **先确认输入。** 优先用停车状态下可复现的导航演示或已有回放，确认能产生真实 CarPlay 导航更新。若演示没有发出更新，结果记为未验证。
2. **确认数值含义。** 对照多个限速变更、车速变化而限速不变、临近电子眼、标志消失、改道、结束导航和断连。核对数值单位及失效时机。一次数字巧合不能确认字段语义。
3. **另查显示路径。** 只读核对仪表导航消息的实际接收方及 HUD 选源，分别记录仪表、HUD 和导航画面的结果。保留原厂 SLIF，不模拟电子眼、不修改车辆告警、不向车辆发送试探值。
4. **评估显示方案。** 只有手机数据可靠、车辆接口用途明确且能清除过期数据时，才评估原厂限速区显示。若仅确认了输入，可先评估中控上标注来源的导航限速；未知或过期时隐藏。不得把中控显示或消息发送成功记作 HUD 验收。
