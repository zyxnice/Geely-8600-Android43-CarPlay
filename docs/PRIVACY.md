# Privacy and diagnostics

## 星越 8600 H53 的导航摘要

1.6.1.68 在目标固件上启用导航诊断。结束路线引导时，应用会尝试将导航字段编号、长度、计数、时间和部分数值变化写入车机共享存储根目录。暂停、切换通道或关闭投屏时也可能保存片段。文件名以 `DiPlay-诊断报告-导航-` 开头，每段最多保留最近 512 KiB 的摘要。

摘要不含原始报文、路名、坐标或认证材料，不自动上传。有存储权限的其他应用可能读取这些文件，卸载应用后文件仍可能保留。请在分享前检查内容。手动导出的完整诊断报告包含更多信息。详见[导航报告设计](adr/ADR-0024-navigation-report-autosave.md)。

1.7.0.69 车测包另存 `DiPlay-诊断报告-限速-*.txt`，导航期间约每两分钟分段。内容包括时间、部分扩展数值、限速措辞的分类与数值、疑似限速牌内部的 24×16 黑白图样及屏幕位置。处理主屏视频关键帧时只在内存中解码，不写入完整画面。可能误选其他标志。报告沿用本地共享存储和容量限制，不自动上传。详见[限速车测证据设计](adr/ADR-0026-limit-evidence.md)。

## General diagnostics

DiPlay's product flow uses local authentication and a direct USB/Wi-Fi connection to the iPhone. No account, remote authentication service or automatic diagnostic upload is used. The iPhone's CarPlay apps have their own internet and privacy behavior.

The head unit stores app preferences, paired-device selections, pairing data and bounded diagnostic logs in app storage. Authentication and pairing material are kept out of Android backup. Uninstalling removes app-private data; exported reports in Downloads remain until you delete them.

You initiate full diagnostic exports. On Geely 8600 H53, version 1.6.1.68 also saves navigation field summaries automatically to shared storage as described above. Full reports include app/device versions, display settings and negotiation, connection transitions, Wi-Fi band/channel and state, and decoder recovery events. The exporter filters protocol payloads, credential-bearing lines and common identifiers. Redaction cannot promise to recognize every vendor-specific string: review reports before posting them publicly. A GitHub issue is public.

Microphone access supports Siri and calls. Bluetooth/Nearby devices and Wi-Fi/Location permissions support discovery and transport. The optional local VPN permission supports the USB link; it does not provide a remote internet VPN.

The verified DiLink 5.1 cluster profile optionally uses Android Usage Access to follow theme and mini-map-card visibility. This permission exposes app-activity history. DiPlay filters the results to four stock BYD cluster activities, processes them locally, and logs only inferred cluster theme/visibility changes. Unrelated activity events are not retained or uploaded. Automatic mode is opt-in; disabling it stops these queries. Usage Access can also be revoked as described in [BYD navigation](BYD_NAVIGATION.md#dilink-51-theme-profile).

The static website has no analytics script or account. GitHub Pages, GitHub and Telegram apply their own policies when you use those services.
