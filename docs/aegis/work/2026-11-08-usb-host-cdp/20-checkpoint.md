# APP 运行时 USB Host / CDP 准备

## 目标与边界

用户要求由 APP 完成 USB 角色与充电模式切换，保留系统默认和持久 ADB 配置。
沿现有有线连接前准备入口，将目标改为 Host（0）/ CDP；不新增开机脚本、常驻轮询或系统默认修改。
本轮仅修改代码、运行本地检查并独立复核，不安装、不重启、不操作车机、不提交或推送。
“APP 准备完成”不等于早于 APP 启动的固件默认已改变，也不保证同一个 OTG 口同时提供 Host 和有线 ADB。

## 基线与实现计划

- 仓库：`main`，HEAD `c690d8a47474b06bb430fd16e4213046f4b5715c`。
- 工作区已有音视频、USB 传输、界面和诊断文档等未提交改动；本任务保留这些改动，不在其上重构。
- 参照：项目 AGENTS.md、docs/BUILD.md；运行时 owner 为 GeelyUsbRuntimeRecovery / Policy / Helper，桥为 GeelyUsbOemBridge。
- 调用链：BootReceiver 按现有自启设置打开 APP；还须启用原有自动连接并保存有线类型才自动进入有线连接。Controller 的初始有线发现调用 IphoneUsbHost.prepareWiredDiscovery，再进入既有恢复 owner。
- 现有 geelyUsb Manifest 已启用 GEELY_USB_RUNTIME_RECOVERY；普通变体及非精确 H53 固件继续禁用。
- 修改统一充电目标及本地就绪检测，补充运行时配置切换日志，保留活动设备保护、故障守卫、取消、租约、重试上限和回滚。
- 用户追加的“已是 Host/CDP 就不操作”覆盖真实 Recovery 入口，因此移除旧的空口等待计时和自动断电重枚举路径、其 helper 私有请求/响应及唯一发现回调；全仓已核对无其他调用。busy role=-1 的独立恢复不变。
- 不改变模块或依赖；删除的 observedDiscovery 只供同一 APP 的 IphoneUsbHost 调用，不是外部分发接口，无需兼容层或新增 ADR。风险涉及 USB 运行时状态及共享入口，需要独立审查实际差异。

## 验收与续接

验收范围：Host/CDP 准备与幂等、原 SDP 转 CDP、DCP 回切后的有限修复、回滚和活动设备保护测试；真实 Recovery 入口已就绪时不启动 helper；API18 helper 与 geelyUsb 编译；独立复核及实际 diff 检查。
实车待后续授权安装，验证 APP 正常入口恢复 Host/CDP、手机枚举和 CarPlay；不以单测或构建替代实车验收。

已实现：统一 CDP 准备与就绪检测；Host/CDP 已就绪时不写入且不启动 helper，仅充电模式不匹配时按需修改；保留活动手机保护和故障回滚，补角色配置及目标日志。
用户追加确认：Host/CDP 已满足时不再切换；已补真实 Recovery 入口多次轮询、跨原等待时限不启动 helper 的 Robolectric 回归，旧空口恢复协议亦已拒绝。
最终本地验证：

- USB 策略 28 项、真实 Recovery 入口 1 项，均通过；退休计时/断电路径对应的旧测试已随代码移除。
- 追加修改后的 shared 全量 747 项中，3 项跳过，1 项 RemoteMfiAuthenticationClientTest 的本地 HTTP 50ms 读取超时；其余未报错。该失败项与上述 USB 两组一起单独重跑，30 项全部通过，未改该无关测试或业务代码。不能把首次全量运行写成全绿。
- common 全量 176 项通过。
- 最终单独执行 `:mobile:assembleGeelyUsb -PgeelyPerformanceStage=B` 成功，包括 API18 helper 编译；未提供认证资产的该 APK 仅作源码构建验证，不作为独立车测安装包交付。
- 独立复核已完成，开机自启说明和旧空口断电分支问题均已修正，无剩余代码阻断项。
- `git diff --check` 通过。开始时 44 个原有未提交文件中，除 IphoneUsbHost 外其余哈希保持不变；IphoneUsbHost 已与任务前原文逐项比较，只有删除 observedDiscovery 一行的本次差异，原有修改保留。

当前结论：APP 代码与本地构建验证已完成，实车行为未验收。本轮未安装、连接、修改或重启车机，未提交/推送。后续仅在用户授权车测后生成带已授权认证资产的独立候选并验证正常入口、开机自动有线连接、角色/模式幂等、手机枚举和实际 CarPlay。
