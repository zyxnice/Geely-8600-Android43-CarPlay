# H53 外接 OTG 口自动 CDP 修复候选

本工具针对 `C3ALFUS / API18 / 06.03.08600.H53.00060` 原厂固件生成离线 ODEX 补丁。当前阶段已完成固件核验和指令回归，Dalvik 加载执行、精确 GC、冷启动与长时间 CarPlay 连接仍待验收。

## 故障依据与修改位置

2026-11-26 两次现场连接均在约五分钟后断开。第二次连续日志记录了完整顺序，`otg_peripheral status=charging` 到达后，原厂 KC2 的 `UsbChargeControl` 收到事件 9，调用 `setOTGDCP`，随后 iPhone 从 USB 总线移除。事件 10 再于八秒后调用 `setOTGCDP`，手机仍未重新枚举。日志中的具体时长属于已观察现象，固件中未找到 USB 五分钟定时器。

修改对象为 `KC2_popview.odex` 内 `com.neusoft.optimus.wheeljack.popview.b.av.a()V`。该方法是外接 OTG 口的自动 DCP 入口。补丁将它转交给同类已有的 `b()V`，由原厂 CDP 方法统一处理 `f=false`、取消延时回调、CDP 日志和 Binder 请求。

该取舍使外接 OTG 口的自动充电策略统一使用 CDP，普通充电场景也受影响。补丁本身不切换 USB 角色，Host 准备仍由原有流程完成。原厂另一 host 端口、充电事件上报、八秒定时器和硬件过流处理保留原指令。其他调用者直接写 DCP 的能力仍然存在。

## 离线构建与回归

参照 `../iflytek-button-only/build_button_only_odex.py` 的固定固件维护方式，复用其中的 DEX 表读取器。工具只读取操作者提供的 OTA ZIP，并验证 build.prop、APK 和 ODEX 的固定身份。输出目录必须位于源码仓库外且尚不存在。

```powershell
python scripts/usb-charge-cdp/test_cdp_odex.py --firmware $FirmwareZip -v
python scripts/usb-charge-cdp/build_cdp_odex.py --firmware $FirmwareZip --output $NewOutputDirectory
```

原 APK SHA-256 为 `8a51847502bf5852260e95532561c40317c7b9eb18be3340eebb2533bbcf6eb9`，原 ODEX SHA-256 为 `6c04baa53fb24c88000f6d710335b9295df60deddd9f97715bacebc49685e486`。生成器交付候选 ODEX 和逐字节差异回执，保留原 APK 的签名配对身份、ODEX 依赖、优化信息、异常表和文件长度。

## Dalvik 指令与 GC 约束

原方法有四个寄存器，`v3` 为接收者。补丁在原 PC 0 调用 CDP 方法，将三个局部寄存器清零后以 NOP 到达原 PC `0x2a` 的 return。两个可达 GC 点复用原有寄存器映射，PC 0 的引用位为 `08`，PC `0x2a` 的引用位为 `0b`。后者标记的 v0/v1 已清为 null，v3 继续保存接收者。

不能在 PC 3 提前 return。Dalvik 把 return 也视为 GC 点，而原 PC 3 位于另一条指令内部，没有对应映射。此反例已由回归用例捕获。原 try 区间 `[0x1b, 0x2a)` 在补丁中为 NOP，原 catch 指令和异常表保持原样。

## 后续验收边界

候选应先在隔离的 API18 Dalvik 进程中使用原 APK 配对加载，以替身 USB Binder 记录调用参数，验证原事件 9 发送 0、候选发送 1、标记与定时器行为以及反复 GC。隔离探针通过后，再进行系统候选的实车安装、回退和连续连接验收。

需要覆盖首次识别、带线启动、普通拔插、重复充电状态事件、超过两次原故障周期的连续播放及供电故障处理。同值 CDP 写入会在重复事件 9 时再次发生，实际 GPIO 与连接行为须实测。当前回执中的 `NOT INSTALLED OR TESTED` 应结合这些边界理解。

此维护工具独立于 DiPlay APK 构建。原厂 APK、ODEX、反编译树、固件和现场日志存放在源码仓库外。
