# DiPlay 内的 H53 USB 连接修复

用户要求将修复放在 DiPlay 内，允许应用修改原厂运行配置，并要求编译 APK 上传 OSS。今天无法配合实车测试。沿用 `release/h53-cap520-nolog`，起始 HEAD 为 `7a9edf4`，工作区干净。

现场证据位于源码库外 `D:/geely/output/usb-recovery-20261126/`。两次 Host/CDP、Apple 配置 6 连接在约五分钟后被原厂充电事件切成 DCP并掉线，第二次完整记录了 status=charging、observer 9、setOTGDCP 与 USB 移除的顺序。临时 SDP 与供电重接曾恢复枚举，再由原有流程回到 CDP。原厂接口未找到独立 CDP 锁。

修复范围为应用管理的运行期模式保护与有界的连接前恢复。原厂 APK/ODEX 维护候选单独保留。先准备 Host，再设置 CDP。只有当前有线目标手机、供电和保护状态明确时允许操作。退出、故障、目标枚举变化和应用死亡时结束运行期保护。无线链路保持现有入口。

参照实现为 `GeelyUsbRuntimeRecovery/Policy/Helper`、`GeelyUsbFdBroker` 的鉴权本地 socket、`GeelyUsbOemBridge` 的固定命令入口、`GeelyUsbIdentity` 的精确枚举身份，以及 `CarPlayController` 的有线发现、openDataPaths 与 close。

验收分为本地策略回归、helper API18/DEX035 与 APK 构建校验、OSS 上传及匿名下载 SHA256 读回。实际挂载、Dalvik helper 与超过两次旧故障周期的实车连接验收仍待用户方便时完成。
