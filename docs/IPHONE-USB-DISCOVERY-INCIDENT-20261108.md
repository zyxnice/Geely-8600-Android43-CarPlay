# 2026-11-08：车机无法识别 iPhone USB 连接的排查记录

记录日期：2026-11-08。本文固定记录当日 16:07—16:15 的现场，不代表阅读时的实时车机状态。用途是为后续连接恢复、候选开发及重启验收提供依据；不是可直接重跑的恢复授权或通用脚本。

## 结论与验收边界

本次出现两个连续但不同的故障阶段：

1. **手机未枚举**：DiPlay 显示“等待 USB 连接 iPhone”，USB1 无 Apple 设备。现场实际角色为 1；原厂启动脚本将此值作为设备角色，而历史成功连接使用主机角色 0。已装测试候选关闭了 USB 自动准备，无法自行切回主机角色。
2. **手机已枚举，数据通道失败**：另一个会话经用户授权切回主机模式和 SDP，随后用户重插左侧数据支路；日志识别到 iPhone。但手机仍为配置 2，DiPlay 打开 USBMUX 失败，未恢复完整 CarPlay 连接。

已证实恢复的是 **iPhone USB 识别**。未证实完整连接恢复、稳定性、重启自动恢复或三秒首画面达标。不能把多项操作后的恢复识别，写成某一个参数单独修复全部故障。

## 对象与候选身份

- 车机：C3ALFUS / Android API18 / 固件 `06.03.08600.H53.00060`。
- 本次开机 boot ID：`6436dd0d-985f-4025-b6b3-97ab300aee6a`。
- 应用：`com.shihab.diplay.repair1.geely8600`。
- 实装 APK SHA-256：`407ed578308f1a7b5f6da92fe9fe4f0145cc1476e69897ebe0a718cb56c01066`；16:08 实际读取 `/data/app/com.shihab.diplay.repair1.geely8600-2.apk` 校验。
- 候选运行日志明确 `runtime=disabled`；对应隔离源码的 `GEELY_USB_RUNTIME_RECOVERY=false`、`GEELY_KERNEL_NCM=true`。它是需单独准备系统链路的测试候选，不能据此认定普通发行包也关闭了自动恢复。
- 用户说明的接法：左侧车机 USB 数据口接数据支路，右侧专用充电口接补电支路，两路合到同一部 iPhone。单口 off/on 读回不能证明手机真正断电。

## 第一阶段：16:07—16:08，无法识别

| 检查项 | 当时直接证据 | 证据含义 |
| --- | --- | --- |
| USB 配置 | `sys.usb.config`、`sys.usb.state`、`persist.sys.usb.config` 均为 `accessory,ncm,adb` | 当前应用配置与持久属性相同；本次未修改它们 |
| 实际角色 | `/proc/driver/usbroleswitch/0/mode=1` | 该固件原厂脚本对应设备角色，不满足已知成功主机模式条件 |
| 充电与供电 | `charging_mode=cdp`；`power=normal, power on`；`pin_fault/status=working fine.` | 软件接口显示供电开启且故障指示正常；不是 VBUS、电流或手机供电实测 |
| USB 枚举 | USB1 无 Apple 下游；框架设备清单无 iPhone | 此时故障在应用打开 USBMUX 之前，不能先归因为 iPhone 接口被抢占 |
| 应用日志 | `sysfsApple=0`、`runtime=disabled`、`WaitingForIphone` | 应用确实等待未出现的手机，自动准备关闭 |
| 驱动绑定 | `snd-usb-audio` 绑定 `3-1.1:1.0`、`3-1.1:1.1` | 当时是 USB3 上另一设备；不能为了 iPhone 连接解绑它 |
| 省电策略 | 手机口 root hub `power/control=auto`，`runtime_status=error` | 策略已为 auto；error 的进一步影响未完成受控验证，不直接认定为根因 |

实车 `/init.neusoft.usb.rc` 明确：`accessory,ncm` 写角色 0；`accessory,ncm,adb` 写角色 1。实车文件 SHA-256 为 `e280fd8a9251cfa1c4ddde6a87f544b5e5e0d489ba1ac0eef7c1edad8b92fefe`，与本地原厂提取文件 `D:/geely/analysis/usb8600/ramdisk/init.neusoft.usb.rc` 一致。

因此，现场证据支持“开机回到原厂设备角色 + 当前测试候选关闭自动准备”的故障机制；没有证据证明昨天的临时试验永久改坏了启动脚本、驱动或供电。完整因果闭环仍需后续受控验证。

## 第二阶段：另一个会话执行的恢复与结果

执行会话：`01a1b3f8-51c2-7f10-8127-7e30db10700d`。本记录会话仅只读核查，没有同时控制车机。时间均为北京时间。

| 时间 | 已核实事件 |
| --- | --- |
| 16:10:35 | 用户点选“允许本次恢复并保留成功状态”；授权包含本次开机临时 HOST/SDP、满足完整身份核验后准备手机 NCM 网卡；不写持久配置、不做供电脉冲 |
| 16:11:24 | 恢复脚本报告 `window_open: HOST/SDP`：配置从 `accessory,ncm,adb` 切到 `accessory,ncm`，角色从 1 切到 0，充电模式从 CDP 切到 SDP |
| 16:12:17—16:12:18 | 归档原始日志已含 Apple `PRODUCT=5ac/12a8/1803`、USB 重新枚举和配置选择记录，说明识别证据早于用户提交重插完成的确认消息 |
| 16:12:21 | 用户确认“已重插左侧数据支路，右侧补电未动” |
| 16:12:22 | 日志 `sysfsApple=1`、`wired iPhone discovered vid=0x5ac pid=0x12a8`，USB 权限已授予；证实恢复识别 |
| 16:12:22 起 | 日志显示 `target=6 active=2`，随后 `OpeningDataPaths` / `Failed`；后续重复出现 `iPhone USBMUX operation failed` |
| 截至 16:15 | 恢复脚本报告等待手机 NCM 超时、`restore_failed: original USB mode readback`、`recovery_exit=8`；没有执行到 `network_ready`，本轮没有启用手机网卡或修改其 `accept_ra` |
| 16:15:00—16:15:18 | 独立只读查询：Apple `05ac:12a8` 已存在，实际配置为 2；`1-1:2.0`、`1-1:2.1` 绑定 `snd-usb-audio`；USB 配置已回 `accessory,ncm,adb`，实际角色却为 -1，充电模式 CDP、供电 on |

角色 -1 及恢复脚本退出 8 是异常收尾，不能写成“回退全部成功”或“成功工作状态已保留”。第二阶段出现的音频驱动绑定是真实新证据，但尚不能仅凭绑定断定它就是 USBMUX 失败的唯一原因。还须核查配置切换请求结果和失败堆栈；不得盲目解绑 USB3 设备或卸载整个驱动。

时间口径修正：先前聊天将 16:12:22 称为“首次识别”不准确；保存原始日志后已确认更早的识别证据。用户点选时间是完成确认消息的时间，不是物理插拔的精确时间；仍无法把 HOST、SDP 和物理重插三项操作各自的效果独立分离。

## 后续开发与复测要求

- 先分清“未枚举”“已枚举但配置不对”“配置正确但接口占用”“数据通道已开但协议失败”，分别取证；MFi ready 不是手机已连接的证明。
- 标识安装候选时核对实际 APK SHA，不能只看相同版本号。关闭自动恢复的受控候选必须明确其对 HOST/SDP、内核网卡的前置条件，不能当作独立开机可用版本交付。
- 每次开机重新读取 boot ID、实际角色、充电模式、设备 VID/PID、配置值和接口驱动。属性名或配置描述符包含 6，不等于当前设备已经在配置 6。
- 网卡名会变化；只按当前 iPhone 的 USB 路径、描述符、ifindex 等身份关联，不能固定认为 usb0 或 usb1 就是手机。
- 后续应验证：原线带手机重启后的自动识别、正常拔插识别、配置 2 到 6 的切换、USBMUX 正常打开、实际 CarPlay 画面和连接稳定性。构建成功或枚举成功不能替代这些验收。
- 本文只记录历史，不授权后续系统写入。仍遵守用户“修改车机配置前先确认”的约定；同一车辆保持一个控制会话，其他会话只读，避免状态互相覆盖。

## 证据入口

以下均为本地证据，不提交原始业务日志或认证材料：

- 已只读拉取并保存执行结果和同期日志，归档目录：`D:/geely/output/iphone-usb-discovery-incident-20261108/`。`recovery-run-r1.txt` 为 283 字节，SHA-256 `5f255a30912893844913a81411657cabd4d680e0c4a4a70f3eb83135afafe9fa`；`recovery-live-r1.txt` 为 36,210 字节，SHA-256 `279dac8e1197b4d0d80824c39cb6411d4c2e1fa59586717f52abc94f8ce9e170`。后续优先查该固定副本，避免车机日志轮转或其他会话继续操作改变证据。
- 执行会话原记录：`C:/Users/meicet/.codex/sessions/2026/11/07/rollout-2026-11-07T11-05-57-01a1b3f8-51c2-7f10-8127-7e30db10700d.jsonl`；重点为 2026-11-08 08:09—08:15 UTC 的授权、执行和结果。
- 恢复脚本：`D:/geely/output/ncm-startup-resume-20261108/restore-connection-once.sh`；只用于核对当时实现，不直接重跑。
- 车机执行结果：`/data/local/tmp/geely-recovery-run-r1-20261108.txt`。
- 车机同期日志：`/data/local/tmp/geely-recovery-live-r1-20261108.txt`。
- 应用持久日志：`/data/data/com.shihab.diplay.repair1.geely8600/files/logs/diplay.log` 及轮转文件；后续可能轮转，读取时核对时间和 PID。
- 原厂 root 入口与读取边界见 [root 诊断说明](GEELY-8600-ROOT-DIAGNOSTICS.md)。
