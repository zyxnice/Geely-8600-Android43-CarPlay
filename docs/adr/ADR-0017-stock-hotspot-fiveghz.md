# ADR-0017：H53 原厂热点默认 5GHz 配置（netd 原生模板重定向）

- 状态: Proposed
- 日期: 2026-12-07
- 作者: Mac（原厂配置定位与候选工具）、Windows Codex（独立验证与测试修复）
- 最后修改: 2026-12-07（测试临时目录所有权修复）
- 相关: `scripts/h53-stock-fiveghz/README.md`；`docs/H53-5GHZ-APP-20261207.md`

当前为离线候选设计，尚未替换车机系统文件；启动完整性、原生 5GHz 初始化及重启持久性仍待实车验证。

## 上下文
H53（API18/C3ALFUS/06.03.08600.H53.00060）原厂 Wi-Fi 热点默认以 2.4GHz（channel 6）启动。实车已证运行中 `wl -i wlan0 csa 1 3 5g149/20` 可将 wlan0 从 ch6 切到 ch149（`wl channel`=149、`wl chanspec`=0xd095），iPhone 关联、音画触控正常。用户要求：**原厂热点开机/重开即使用合法 5GHz（目标 149/20MHz，不改国家码）**，不依赖 DiPlay App 触发、不靠开机后轮询补 CSA。

直接代码证据（Ghidra 同 SHA `0159a695` + 本机 Thumb 复算）：netd `SoftapController::setSoftap`（FUN_0001b494）在每次 `softap set` 以固定模板写 `channel=6`/`hw_mode=g` 到 `/data/misc/wifi/hostapd.conf`；`softap startap`（FUN_0001b1ac）仅 `fork`+`execl` hostapd 读该文件，不重写。分发器 FUN_00014ff4：`0x150c2→set`、`0x15042→startap`。框架 WifiStateMachine 的 `set→startap` 流程即以此模板冷启动。

## 决策
对 `/system/bin/netd` 做**最小、可逆、版本锁定**的离线补丁，把 setSoftap 的 base 模板指针从硬编码 `channel=6`/`hw_mode=g` 模板，重定向到放在首 RX PT_LOAD 零尾隙（file 0x104e0）的新 `channel=149`/`hw_mode=a` 模板（保留 3 个 `%s`=max_num_sta/interface/ssid 及其余字段与 NUL），并把该段 `p_filesz/p_memsz` 由 0x104e0 扩到 0x1055e。共 131 字节改动，仅落在 3 个预定区；原模板原样保留（不再被引用）；文件大小不变；SSID/PSK/max_num_sta 及其余 netd 网络逻辑字节不变。候选 SHA `8f3d8467…`，逆向可回到原件 SHA。

## 正面后果
- 预期让框架驱动的原厂热点在 `set→startap` 时生成 5GHz 配置，无需 App 或开机后轮询/守护/CSA 循环；目标上的首次初始化仍需验证。
- 改动面小且字节级可逆；非 SoftAP 的代码字节未改变，实际网络功能回归仍需验证。

## 负面后果 / 风险
- **无自动 2.4 回退**：若 hostapd **首次 5GHz 初始化失败**，AP 根本不会起来；与 App-46"准备失败→保留健康 2.4 并提示"不同——那条分支救不回一个从未启动的 AP。本 ADR **不**新增自动守护或切频循环来补这个差异（刻意保持最小面）。
- netd 影响全机网络；写坏/起不来会牵连联网，远程 ADB 可能一并失联 → 需本地恢复通路。
- hostapd 冷启动 5GHz 的参数充分性（是否需 country_code/ieee80211d/ht_capab）为推断未证；运行中 CSA 可用 ≠ 冷启动可用。

## 备选与不选理由
- **原位把 `channel=6` 改 `149`**：会把字符串从 10 字节扩到 12 字节，踩后方仍在用的 `wpa-psk` 等字符串——不选。
- **App 层（DiPlay）连接前/中切频（App-46）**：已单独交付，但依赖 App 运行且是运行时 CSA，不是"原厂默认即 5GHz"，不满足本需求——保留为互补方案，非本目标。
- **改国家码/关 SELinux 以放行信道**：明确禁止（CN/0 已允许 149，无需；且属破坏性/合规风险）。
- **系统启动钩子（init.rc 注入起 hostapd）**：通常仍先 2.4 再切，混淆"原生 5GHz 冷启动"，且面更大——仅在原生生成处不可行时才比较，当前不采用。

## 撤销条件（Revocation）
出现任一则撤销/回退到原 netd：
- 实车 hostapd 冷启动 5GHz 失败或不稳定（无 AP / 掉线 / 关联失败 / 音画异常）；
- 目标分区不可写或启动完整性不放行；
- 无可靠的**本地**恢复通路（不依赖远程 ADB）；
- 任何对 netd 其它网络功能的回归。
回退件：`candidate/netd.restored`（与原件逐字节相同，SHA `0159a695`）。

## 变更历史
- 2026-12-07 创建（Proposed）。R0 候选 + 工具；R1（工具输出覆盖保护 + strict restore）已修复并回归；R2（撤回"API18⇒无 verity⇒开机不校验"过强结论，改为静态观察 + 运行态未知）已在 REPORT/STATUS/DELIVERY 统一。实车写入/重启/5GHz 首启/本地恢复仍为门禁。
- 2026-12-07 Windows 修复 R3：宿主测试使用本次独占的 TemporaryDirectory，仅清理自己创建的目录；加入原件放在既有 `OUT/_scratch` 内仍保持完整的回归。
