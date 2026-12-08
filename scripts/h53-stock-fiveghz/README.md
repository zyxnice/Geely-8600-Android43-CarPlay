# H53 原厂热点默认 5GHz

原厂热点经自身配置生成和启动流程使用 5GHz，不依赖 DiPlay 或后台反复切频。2026-12-08 已完成目标车机永久写入、新启动验证及用户音画触控验收；实际为主信道149、中心151、40MHz。完整断电冷启动、长期行驶及最终手动恢复操作尚未验证，见 [实装记录](../../docs/H53-STOCK-FIVEGHZ-20261208.md)。

适用对象仅为 API18 / C3ALFUS / `06.03.08600.H53.00060`。原厂 ELF、反汇编、生成二进制、现场日志不入库；原始资料和完整证据保留在原任务目录。

## 原理与边界

同 SHA 原厂 netd 的 native 代码显示：`softap set` 经配置生成函数生成 `/data/misc/wifi/hostapd.conf`，使用固定 `channel=6`、`hw_mode=g`；`startap` 另行启动 hostapd 读取该文件。候选保留相同调用链，把生成函数引用的完整模板改为 `channel=149`、`hw_mode=a`，保留 3 个 `%s` 的顺序、SSID/密码、接口、安全模式、最大客户端数及其余字段。

新模板放入已核对的零空隙，调整相对指针及首 RX PT_LOAD 的文件/内存长度。文件长度不变，共 131 个实际变化字节；代码、原模板及 WPA 字符串保持原样。详细取舍见 [ADR-0017](../../docs/adr/ADR-0017-stock-hotspot-fiveghz.md)。

- 原件：71,300 字节，SHA-256 `0159a6954584f35596ef1657cdef48680d18c8f90d6728bce6ff9c0894ac6454`。
- 候选：71,300 字节，SHA-256 `8f3d84677ff205dd23132a938a8aec595411b1be46e61f32fa6dde1e36825e2b`。
- 恢复输出：与原件逐字节相同。
- 目标主信道149依据该车CN/0允许列表；实车原生启动为40MHz（149l/0xd897），不能从模板推定20MHz。不修改国家码或校准。

## 离线生成、验证与恢复

需要 Python 3。以下大写参数由使用者替换为本地文件或目录，不是车机路径。工具只操作显式输出，不含部署逻辑。

```text
python scripts/h53-stock-fiveghz/netd5ghz.py patch --in ORIGINAL_NETD --out NEW_CANDIDATE
python scripts/h53-stock-fiveghz/netd5ghz.py verify --in ORIGINAL_NETD --candidate NEW_CANDIDATE
python scripts/h53-stock-fiveghz/netd5ghz.py restore --candidate NEW_CANDIDATE --out NEW_RESTORED
```

工具拒绝未知原件、错误候选、输入/输出同一实际文件、符号链接输出和既有未知输出。新输出以独占方式创建；独立既有输出内容完全相同时只读确认后幂等返回。恢复仅接受本版完整候选，不把任意部分损坏文件当作已知候选。

## 宿主验证

```text
python scripts/h53-stock-fiveghz/test_netd5ghz.py ORIGINAL_NETD NEW_OUTPUT_DIR
python scripts/h53-stock-fiveghz/test_scratch_ownership.py --original ORIGINAL_NETD
```

主套件覆盖生成、字节范围、格式参数、恢复、错误输入/候选、同路径/链接别名、既有未知输出和重复运行不改写。第二项回归将原件副本及外来文件放入既有 `OUT/_scratch`，确认运行测试后仍完整。临时负例使用本次独占目录，结束仅清理该目录；不删除调用者的 `_scratch`。平台不支持链接测试时明确报告跳过。

这些检查不执行 ARM 程序，不启动 netd/hostapd，不能代替目标 ELF loader、原生热点和真实 CarPlay 验收。

部署安全回归在Linux/WSL运行，无第三方依赖：

```text
python3 scripts/h53-stock-fiveghz/test_deployment_safety.py
```

直接提取当前脚本函数，验证真实临时文件原子恢复、旧临时件保留、错误哈希/链接拒绝、自己与外来锁、只读恢复失败退出码、挂载/时钟未知默认拒绝或回退。它不模拟车机挂载成功、无线成功或重启成功。

## 受控部署与本地恢复

`persistent-install.sh` 固定锁定本车CPU Serial及固件；不是通用一键刷机脚本。维护者须先通过现有OEM桥核对目标，准备已验证的原件/候选、本次root-owned暂存目录及精确哈希。不得在其它车辆/版本上直接运行。

本轮顺序：`prepare`（原件备份及临时启动钩子）→`probe`（init同步root守护存活）→`exercise`（真实system文件系统两个专属文件恢复）→`install`（先arm，再解除已验证bind，原子写永久候选，不重启网络）→受控重启→实际RF/手机/4G验收→`ack`→守护停止→`finalize`。完成后原厂install-recovery.sh逐字节恢复，长期开机不运行本次临时守护。

`boot-guard.sh` 在安装验证阶段默认等待本boot业务确认，未确认则本地还原原netd及原启动脚本并重启；回退执行不依赖联网。成功确认可以走已恢复的调试连接。恢复写盘故障有界重试，保留armed供后续启动重入，不承诺硬件I/O故障或掉电完全无风险。

车机应用列表的独立[热点恢复工具](../../tools/h53-hotspot-recovery/PRODUCT.md)只在用户停车确认后调用固定 `manual-restore`，校验备份、写回原厂netd并重启。无网络权限、开机广播或外部命令参数。此操作恢复2.4GHz Wi-Fi，不改变4G SIM制式。

## 实装前必须核验

1. 现场设备唯一身份和在役 netd 必须与本版匹配；读取实际挂载链、owner/mode/SELinux context、可写性与启动完整性。固件静态扫描未发现 verity，不代表运行中的设备无完整性强制。
2. 必须验证独立于 netd/热点联网的本地恢复通路，保留精确原件；只有远程 ADB 上的备份不能证明网络异常后仍可恢复。不通过关闭 SELinux或改国家码绕过。
3. 停车受控验证目标进程实际载入的候选、原厂生成配置和真实射频。排除 DiPlay/手动 CSA 干预，验证原生 5GHz 首次初始化、热点关闭再开、整机重启以及 iPhone 音画触控和重连。

**netd候选自身及验收后的长期运行不做自动2.4GHz回退。** 安装验证阶段的临时boot guard另有无ACK默认还原；不是反复切频。原生5GHz失败时热点可能未启动，已撤回的App46健康旧热点分支不能代替本地恢复。原生启动及恢复路径的实车证据不能用宿主测试代替。
