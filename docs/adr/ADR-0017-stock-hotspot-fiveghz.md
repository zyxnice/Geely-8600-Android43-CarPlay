# ADR-0017：H53 原厂热点默认 5GHz 配置（netd 原生模板重定向）

- 状态: Accepted
- 日期: 2026-12-07
- 作者: Mac（原厂配置定位与候选工具）、Windows Codex（独立验证与测试修复）
- 最后修改: 2026-12-08（原厂持久实装、新启动业务及4G验证；独立本地恢复工具）
- 相关: `scripts/h53-stock-fiveghz/README.md`；App 方案历史提交 `8b2931a`（已由 `836457c` 回滚，未装车）

2026-12-08 已在指定车机永久写入并通过新启动验证，用户确认音画触控正常。实测主149/中心151/40MHz；4G出口DNS及HTTP通过，临时启动钩子已撤回原件。完整断电冷启动、长期行驶及实际手动恢复仍为未覆盖项，见 `docs/H53-STOCK-FIVEGHZ-20261208.md`。

## 上下文
H53（API18/C3ALFUS/06.03.08600.H53.00060）原厂 Wi-Fi 热点默认以 2.4GHz（channel 6）启动。历史CSA试验可运行在149/20MHz；本轮原生启动实际为149l/40MHz（中心151），两者不能混用。用户要求：**原厂热点开机/重开即使用合法5GHz（主149，不改国家码）**，不依赖DiPlay触发、不靠开机后轮询补CSA。

直接代码证据（Ghidra 同 SHA `0159a695` + 本机 Thumb 复算）：netd `SoftapController::setSoftap`（FUN_0001b494）在每次 `softap set` 以固定模板写 `channel=6`/`hw_mode=g` 到 `/data/misc/wifi/hostapd.conf`；`softap startap`（FUN_0001b1ac）仅 `fork`+`execl` hostapd 读该文件，不重写。分发器 FUN_00014ff4：`0x150c2→set`、`0x15042→startap`。框架 WifiStateMachine 的 `set→startap` 流程即以此模板冷启动。

## 决策
对 `/system/bin/netd` 做**最小、可逆、版本锁定**的离线补丁，把 setSoftap 的 base 模板指针从硬编码 `channel=6`/`hw_mode=g` 模板，重定向到放在首 RX PT_LOAD 零尾隙（file 0x104e0）的新 `channel=149`/`hw_mode=a` 模板（保留 3 个 `%s`=max_num_sta/interface/ssid 及其余字段与 NUL），并把该段 `p_filesz/p_memsz` 由 0x104e0 扩到 0x1055e。共 131 字节改动，仅落在 3 个预定区；原模板原样保留（不再被引用）；文件大小不变；SSID/PSK/max_num_sta 及其余 netd 网络逻辑字节不变。候选 SHA `8f3d8467…`，逆向可回到原件 SHA。

## 正面后果
- 框架驱动的原厂热点在 `set→startap` 时生成5GHz配置，已实车验证原生首次初始化及新启动；无需App或开机后轮询切频。
- 改动面小且字节级可逆；非 SoftAP 的代码字节未改变，实际网络功能回归仍需验证。

## 负面后果 / 风险
- **netd候选自身无自动2.4回退**：原生首次5GHz失败时，候选本身不能保留健康旧AP。安装验证阶段另有临时本地boot guard默认无ACK回退；完成后撤回该启动钩子，长期运行不循环守护或切频。用户可从独立本地工具手动恢复原厂配置。
- netd 影响全机网络；写坏/起不来会牵连联网，远程 ADB 可能一并失联 → 需本地恢复通路。
- 离线阶段的参数充分性疑问已通过本次原生初始化和软件重启验证；运行CSA本身不足为证。完整断电及长期环境仍未知。模板只配149/a，不能承诺20MHz，当前驱动实际选择40MHz。

## 备选与不选理由
- **原位把 `channel=6` 改 `149`**：会把字符串从 10 字节扩到 12 字节，踩后方仍在用的 `wpa-psk` 等字符串——不选。
- **App 层（DiPlay）连接前切频（App-46）**：曾单独构建，未装车；依赖 App 运行且使用运行时 CSA，不满足本需求。2026-12-08 已按用户要求回滚该实现，车机保留原 45 版诊断 App。
- **改国家码/关 SELinux 以放行信道**：明确禁止（CN/0 已允许 149，无需；且属破坏性/合规风险）。
- **系统启动钩子（init.rc 注入起 hostapd）**：通常仍先 2.4 再切，混淆"原生 5GHz 冷启动"，且面更大——仅在原生生成处不可行时才比较，当前不采用。

## 撤销条件（Revocation）
出现任一则撤销/回退到原 netd：
- 实车 hostapd 冷启动 5GHz 失败或不稳定（无 AP / 掉线 / 关联失败 / 音画异常）；
- 目标分区不可写或启动完整性不放行；
- 无可靠的**本地**恢复通路（不依赖远程 ADB）；
- 任何对 netd 其它网络功能的回归。
回退件：`candidate/netd.restored`（与原件逐字节相同，SHA `0159a695`）。

部署时临时采用init现有flash_recovery同步本地守护：默认无本boot业务ACK即原子还原netd/原hook并重启，成功ACK仅取消回退。先通过init存活及真实system专属文件恢复演练，再新启动验收；成功后恢复原hook。未把缺物理USB等同于缺本地自动恢复，但物理USB/recovery仍未验证。最终另提供本地手动恢复入口，执行前确认停车及重启。原DiPlay保持45，App46源码已回滚。

## 变更历史
- 2026-12-08 按用户要求撤回 App-46 实现，同步历史关联；原厂候选仍待实车部署与验收。
- 2026-12-08 原厂8f3d候选永久写入，新启动RF与手机业务、4G DNS/HTTP通过，临时hook恢复70c原件；决策转Accepted，保留未覆盖项。
- 2026-12-07 创建（Proposed）。R0 候选 + 工具；R1（工具输出覆盖保护 + strict restore）已修复并回归；R2（撤回"API18⇒无 verity⇒开机不校验"过强结论，改为静态观察 + 运行态未知）已在 REPORT/STATUS/DELIVERY 统一。实车写入/重启/5GHz 首启/本地恢复仍为门禁。
- 2026-12-07 Windows 修复 R3：宿主测试使用本次独占的 TemporaryDirectory，仅清理自己创建的目录；加入原件放在既有 `OUT/_scratch` 内仍保持完整的回归。
