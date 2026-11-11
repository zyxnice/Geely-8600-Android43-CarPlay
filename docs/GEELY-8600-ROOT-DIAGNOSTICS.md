# 吉利 8600 原厂 root 命令桥与诊断

最后核验：2026-11-07。适用范围仅为当前已验证的 C3ALFUS / API18 / `06.03.08600.H53.00060` 车机。用户已授权本次 CarPlay 排障使用 root；其他任务仍按其授权范围执行。

## 已验证入口

使用仓库已有脚本 `scripts/invoke-geely-oem-command.ps1`。脚本先校验板型、API和完整固件号，再调用原厂 Binder 服务 `usbprotect` 的 transaction 22，将 UTF-8 命令（含结尾 NUL）按 byte[] 长度及对齐 i32 发送。

这条路径由原厂服务执行命令，不依赖 `su`，不要求 `adb root`，也不把普通 ADB shell 永久变成 root。当前普通 shell 是 uid2000；原厂桥执行 `id` 实测返回 `uid=0(root) gid=0(root)`。

```powershell
$adb = 'D:/AndroidSDK/platform-tools/adb.exe'
$car = '127.0.0.1:15556'
$bridge = 'D:/geely/DiPlay-Geely-Android43/scripts/invoke-geely-oem-command.ps1'
& $adb devices -l
& $bridge -AdbPath $adb -Serial $car -Command 'id'
```

成功返回是 Binder Parcel，右侧 ASCII 区可看到 `uid=0(root)`。不能只凭 `service call` 退出码为0或服务存在判断 root 已可用。历史上曾出现 `usbprotect` 存在但底层 `COMMOND_Server` 未注册的情况；当前已通过实际 `id` 验证。

## 长输出取证

原厂桥返回内容有限，长日志先写本次专用临时文件，再用普通 ADB 拉回。2026-11-07 实测 root 创建的文件普通 shell 无法直接读取；仅对本次诊断文件设置0644后，拉取成功。不要扩大到USB设备节点、系统目录或已有业务文件。

```powershell
# 每次使用独立文件名；下面名称对应本次实测记录。
& $bridge -AdbPath $adb -Serial $car -Command 'dmesg > /data/local/tmp/geely-usb-kernel-20261107-0956.log; chmod 0644 /data/local/tmp/geely-usb-kernel-20261107-0956.log'
& $adb -s $car pull /data/local/tmp/geely-usb-kernel-20261107-0956.log D:/geely/output/root-usb-diagnostics-20261107/kernel.log
```

命令字符串使用 PowerShell 单引号，避免 `$`、反引号或命令替换在本机提前展开。包含复杂循环时先按现有 UTF-8/LF 脚本方式传送，再通过桥启动指定脚本。日志不上传公共OSS。

## 本次能力检查

- root `id` 成功；root `dmesg` 成功读取当时缓冲区，仅81字节的一条 MFD 中断警告。不能由此推断 USB 无错误。
- `/proc/filesystems` 包含 debugfs。临时只读挂载到 `/data/local/tmp/geely-debugfs-20261107` 后，`/proc/mounts` 确认 `debugfs ro`。
- 挂载后 `usb/` 下只有 `devices`，没有 `usbmon`。因此这次未获得 USB URB 抓包入口，不能再把它描述成仅因 shell 权限不足而不可见。
- `/proc/config.gz` 当前未找到，未因此断言内核编译配置。
- 读取及目录核验完成后卸载临时 debugfs，并核对挂载记录消失；不改启动挂载配置。
- 未安装su、未修改adbd、未重挂载/system为可写、未更改USB角色、配置或设备节点权限。

临时只读 debugfs 检查命令（仅在确认本次目录尚未挂载时使用）：

```powershell
& $bridge -AdbPath $adb -Serial $car -Command 'mkdir -p /data/local/tmp/geely-debugfs-20261107; mount -t debugfs -o ro debugfs /data/local/tmp/geely-debugfs-20261107'
# 用长输出方式导出 /proc/mounts 与该目录下 usb 的实际清单。
& $bridge -AdbPath $adb -Serial $car -Command 'umount /data/local/tmp/geely-debugfs-20261107'
& $adb -s $car shell 'cat /proc/mounts | busybox grep geely-debugfs'
```

## CarPlay 问题的证据边界

本次独立 JNI 诊断在实际 NCM OUT 启动短包捕获 `nativeErrno=110`（超时），90字节请求约1994ms返回。它没有证明是手机、线材、主控或驱动中的哪一方造成等待，也没有证明USBMUX零字节失败已解决。

原始证据位于 `D:/geely/output/root-usb-diagnostics-20261107/` 和 `D:/geely/output/ncm-errno-20261107/`。3秒接入及60 FPS目标仍未验收。
