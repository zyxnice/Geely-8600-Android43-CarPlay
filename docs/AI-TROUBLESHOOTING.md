# DiPlay 排障与后台重试检查

先读[安装指南](AI-INSTALL.md)第 1、2 节，核对目标和已获授权。仅诊断时保持只读，缺少通道就分析已有记录。不主动打开调试、安装、停应用、重启或修改设置。涉及车端操作时停车上电，行驶、离车或车主叫停立即停止。

## 先取能比较的样本

以下 SERIAL 用已核实的车机标识，PKG 依问题换成下文指定包名。设备不支持某条命令时记录缺口，不提权。先确认该包已安装、被禁用还是确已移除。路径、包列表和包状态交叉核对，空输出或权限错误不能当作卸载。

```text
adb -s SERIAL shell cat /proc/sys/kernel/random/boot_id
adb -s SERIAL shell pm list packages
adb -s SERIAL shell pm path PKG
adb -s SERIAL shell dumpsys package PKG
adb -s SERIAL shell ps
adb -s SERIAL shell dumpsys activity services
adb -s SERIAL shell top -n 4 -d 2 -m 15
adb -s SERIAL shell cat /proc/meminfo
adb -s SERIAL shell dumpsys meminfo
adb -s SERIAL shell dumpsys media.audio_flinger
```

记录车端开始时间、boot_id、版本、连接方式、目标进程与实际负载。分别在本地用两个有时限的采集进程读取日志，覆盖至少 60 秒的新事件，结束时只停本地采集。

```text
adb -s SERIAL logcat -b main -v threadtime
adb -s SERIAL logcat -b system -v threadtime
```

- 不清缓冲，不把采样前的旧日志计入。原始记录只留本地。按起止时间、包名、调用者、PID 和事件去重，统计缺服务、重启及崩溃次数。断流、采集失败、调用者未运行或时间不足都写“证据不足”，不填零次。
- 需要修复时，一次只改一项，前后同负载各至少 60 秒。比较空闲与播放音乐加动态地图两种场景时，分别报告多轮 CPU 和 PSS。短时 top 只用于初筛，低 MemFree 不能单独判断内存不足。
- 只有出现相应故障才进入下列分支。删包、清理地图、改 5GHz 系统文件和讯飞仅按键 ODEX 补丁都不属于常规安装。原厂功能和数据默认保留。

## 会员中心已移除，系统仍反复拉起

包名 `ecarx.membercenter`。若包仍在且报数据库 8→6 降级崩溃，应核对版本和数据兼容性，不清数据。只有包已移除，ActivityManager 仍反复报告该包 `Unable to get package info` 且存在服务重启记录，才考虑下面的处理。

1. 留下日志、服务记录和旧 boot_id。历史普通 force-stop 无效，不反复杀进程。
2. 确认能恢复连接并取得车主的整机重启授权，停车重启一次。核对同一车辆、boot_id 已改变和开机已完成。
3. 稳定后同条件复查包、进程与启动事件。仍有重试就定位实际调用者，不循环重启，不改 framework。历史重启后未再见拉起，当时没有同负载 CPU 对照。

## 讯飞每两秒请求已卸载的高德

仅当以下条件**全部成立**，才向车主说明兼容服务方案。

- 固件精确匹配 `06.03.08600.H53.00060`，讯飞 `com.iflytek.cutefly.speechclient` 正在运行。
- 高德 `com.autonavi.amapauto` 确已移除。仅禁用时不装。
- 新日志反复出现 `NavigationService not found`，目标 action 为 `com.iflytek.navigationservice.NavigationService`。
- 用 `adb -s SERIAL shell dumpsys package` 核对服务解析表与现有绑定，没有其他同 action 服务。已有 `com.geely.navigationbridge` 稳定绑定就跳过，异常先查原因。

### 明确取舍后再安装

独立兼容服务承接旧导航 Binder 接口及回调，导航业务返回不可用，位置返回空。它不恢复原车语音导航、不转发到 iPhone、不关闭讯飞监听。车主可用 CarPlay 导航或 Siri。需要原车高德功能时优先评估恢复匹配原件。

车主同意加装后，按安装指南第 3、4 节的校验和传输方法，使用**下列兼容包身份**，不要套用 DiPlay 包名和哈希。

- [下载导航兼容服务 1.0](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/download/navigation-bridge-v1.0-20261103/Geely-NavigationBridge-1.0-20261103-66f37f2d008a.apk) · 847,924 字节 · `com.geely.navigationbridge`
- 文件 SHA-256 为 `66f37f2d008a414688362df8a921796058f89583d04f7085783d5995a22efc1d`。
- 证书 SHA-256 为 `f2ea4c3ab5186fc4aa783c8f09c5a52a32f9fda8c4537283ca8d495e3f6c6d79`。要求 minSdk 18、v1 签名和单个 DEX035，服务包无桌面入口。

确认尚未安装兼容服务后执行 `adb -s SERIAL shell pm install DEVICE_APK`，检查回执并回读文件。等讯飞自动绑定。仅新包处于 stopped 且需要激活时，执行一次 `adb -s SERIAL shell am startservice -n com.geely.navigationbridge/.GeelyNavigationService`，随后让服务自行结束启动并等待绑定。

### 验证与恢复

核对 `GeelyNaviBridge` 连接、回调注册 `accepted=true`，用 `adb -s SERIAL shell dumpsys activity services com.geely.navigationbridge` 确认绑定方为讯飞。讯飞持续运行、绑定保持有效、至少 60 秒无新重试或崩溃，才算该窗口通过。历史安装前 30 秒有 14 次，重启后 65 秒未再出现。历史数据不替代本次采样，也不要求新车额外重启。

另记 DiPlay 退出与下次自然启动后的绑定、语音、电话、音乐及车控。恢复高德前先备齐原件和方案，获授权后移除兼容包再恢复高德，避免两个服务竞争。保留 `ecarx.naviservice` 和原厂 HUD 接收端。详见[历史实车记录](OEM-APP-REMOVAL.md)。

<a id="steering"></a>

## 方向盘左右键不切歌

- **仪表菜单正在接收按键**　左右键此时用于仪表。按原厂设计，再短按右侧双矩形键可切回中控。弯箭头负责菜单内返回，多次按下会重置约 10 秒的等待时间。标有 MODE 的键用于切换音源。已从原厂日志核实超时行为，双矩形键手动切回仍待单独实测。
- **已回到 CarPlay 但左右键仍在搜台**　核对是否为 68 版。停车后先停止原厂电台，回到 DiPlay 全屏并恢复音乐，再按一次下一首。仍有问题时按[车测清单](TESTING.md)记录操作顺序、音频焦点和媒体键接收者。68 修复了这条路径，最初意外进入电台的原因仍未确定。
- **滚轮内按无反应**　确认投屏在前台、已退出仪表和 HUD 调整、没有使用 Siri 或通话。短按松开后检查播放状态。上下拨动仍调音量，长按不切换播放。

## 59 无线音乐起播与音画偏差

1. 先核对实装 APK、输入源、连接方式与设置。59 在 57 的连接逻辑与 58 的玻璃界面基础上调整 H53 无线 AAC 主媒体，保留默认 300 ms 设置和 520 ms 音轨容量。请勿为试验清数据或改系统音量。USB、通话、导航和 Siri 需要独立验证。
2. 按进程、stream 和 audioStream 看同一轮日志。`track_plan` 中的 `gapPrime` 只表示规格匹配，只有 `track_play` 的 `startupPrefixFrames > 0` 才代表实际预填。`startup_head` 的未观测值为 `-1`，不记为 0。结合 `inputUnavailable`、`dropped`、`writeErrors`、`rebuffers` 与用户听到的停顿定位。
3. 车主要求实测时，使用同一手机、音量和带同步标记的本地视频，同时拍摄手机画面并录下喇叭声音。用无线声画偏差减去手机外放对照，每种至少三次独立起播，首拍与后续分开报告。再连续播放至少 10 分钟并拖动地图，检查切歌、暂停恢复、漏首音及断音。抖音另取同一片段。模拟器播放头提前不能证明实车出声提前。
4. 按进程、attempt 和 gen 区分各次 `CONNECTION_TIMING`。冷启动、热点已开、断开重连分开记录。用 `summary=end` 且 `outcome=displayed` 的 `totalMs` 描述请求到软件观察到出画。恢复另看 `lossToDisplayMs`。`queueToWriteUs` 只表示本地写完。54 的 `controllerAgeMs` 截止会话激活，跨版比较要统一外部录像起止点。

详见[59 交付记录](RELEASE-59-20261212.md)和[车测清单](TESTING.md)。保留“未测”和失败样本，不能将缺失记录按成功统计。

## 连接和声音

| 症状 | 优先检查 |
| --- | --- |
| 无线连不上 | 原车已配对的目标 iPhone、实际热点、手机关联、授权和失败阶段。不要默认修改热点频段 |
| 无线有画面无声 | 目标手机 A2DP 是否被原系统占用，会话结束是否恢复。保留 HFP 通话和配对，不关蓝牙总开关 |
| 导航音量异常 | 原厂独立路由、音频焦点与媒体 stream 23、导航 stream 11。这是流编号，不能当音量值 |
| USB 只充电 | 数据线、Host 角色、Apple 枚举、驱动、供电和 `pin_fault`。不关闭过流保护、不循环断电 |
| HUD 闪烁或讯飞空闲录音 | 分别核对导航数据来源和录音轨。不启用已撤回的 HUD 独占，讯飞仅按键实验尚未通过验收 |

最后报告本次窗口和负载、前后次数、CPU/PSS、具体变更与回退、用户确认及未测项。重试消失无法单独证明整车提速。连接与音频的实测记录分开报告。
