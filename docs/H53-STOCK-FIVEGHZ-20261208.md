# 原厂5GHz实装与App回滚历史记录

本页保留2026-12-08早间原厂安装、46撤回及离车状态。晚间49已安装并显示实际5GHz，但CarPlay重连未通过；最新记录见[当前状态](GEELY-8600-STATUS.md)与[最近调整](CHANGES-20261208.md)，不以下文旧45实装/08:45掉线覆盖晚间事实。

适用目标：C3ALFUS / API18 / 06.03.08600.H53.00060，CPU Serial `070ba1d4ee7f9544`。用户已明确停车、车机和iPhone就绪，授权原厂永久5GHz及撤回App频段代码。

## 结果

- 原厂netd候选71300字节，SHA256 `8f3d84677ff205dd23132a938a8aec595411b1be46e61f32fa6dde1e36825e2b` 已永久写入，原文件0755/root:shell元数据保留，system恢复只读。原件0159a695逐字节备份保留在车机root专属维护目录和Windows。
- 新启动 `de976606-6381-48d2-996a-95f22062e1a7`，无临时netd bind；init的netd进程PID2319路径及磁盘8f3d与部署一致，原厂生成channel149/hw_mode=a。真实RF `149l (0xd897)`，主信道149、中心151、40MHz。没有用CSA补切。此次新PID未单独读取/proc/PID/exe哈希，不能把启动/文件一致性推断写成新PID哈希直接核验；此前临时/永久写入时旧PID21772已直接核8f3d。
- 用户在这轮开机后明确确认“画面、声音、触控都正常”。
- 4G出口为tbox0，DNS192.168.225.1；新启动后未补写DNS即解析公网域名并HTTP探测成功。Wi-Fi 5GHz与SIM 4G是两条链路。
- 安装守护接受本boot业务确认后退出。原厂install-recovery.sh恢复SHA256 `70c427a0a3675d367ac79bd87224ab085ebc21ea703b2257127e698dbedbd5d4`，phase committed，不留开机切频循环。
- App46从未装车；836457c精确撤销8b2931a涉及19文件。车机仍为45/1.2.13-FORENSICS，原取证功能保留。回归shared941/common346零失败（跳过6/4），Lint零错误6既有警告，构建通过，独立审查无P1/P2。

## 已处理的测试问题

1. 旧toolbox `id -u`仍输出整行，改用实际验证的BusyBox数字形式。
2. 临时重启netd后Java连接器需约5秒重连；提前开热点失败发生在fwreload、未到set，不归因为5GHz不支持。加入等待后走通原厂set/startap。
3. 原149/20门禁误把HT40中心151判失败，真实快照证明配置149/a且149l/0xd897。修正射频判读；不是继续修改候选二进制。有效瞬态探针已归档任务目录，不作为通用仓库脚本。
4. 调试重启netd清掉运行态resolver，恢复原ifdns/defaultif后正常。永久安装解除专属bind并原子换文件，保持现有进程；新启动标准流程自行恢复DNS，已独立验证。
5. 执行中的netd持有bind，普通umount返回EBUSY；只对已验证专属文件bind lazy detach。写盘前worker和PID1都必须暴露原0159且无bind，再原子写候选。实际原PID21772保持5GHz，未因此重启网络。

## 本地恢复工具

独立应用“热点恢复”，package `com.geely.h53.hotspot.recovery`，version2/1.0，APK9836字节，SHA256 `350a1a37e988ff0b9ef16eaa1610c85e80e383db5aae73def180f55ea6727fd6`。API18/Dex035/v1签名及独立审查通过，无网络权限、开机广播、后台切频服务或外部命令参数。

使用路径：车机应用列表→热点恢复→恢复2.4GHz并重启车机→确认已完全停车后继续。取消不执行恢复。固定root脚本检查本车身份、原件哈希、部署状态、无bind及独占锁，再原子恢复原厂netd、恢复只读、释放自己的锁并请求重启。最终正按钮会撤销本轮永久5GHz设置。

## 证据与限制

本轮完整现场文件保留在原任务目录 `D:/temp/carplay-disconnect-20261204`，关键文件：`stock5g-persistent-install2-20261208.txt`、`stock5g-newboot-20261208.txt`、`stock5g-mobile-http-head-newboot-20261208.txt`、`stock5g-guard-accepted-newboot-20261208.txt`、`stock5g-finalize-20261208.txt`，以及独立审查报告。原厂二进制、日志和生成APK不入库。

已验证init同步UID0守护存活，以及真实system文件系统上同一原子恢复函数的专属文件演练；未故意制造损坏netd去测试完整失败启动→600秒超时→关键文件恢复→重启链。物理USB/recovery入口未验证。

重启窗口记录了中间boot `97da0676-7786-4392-bca3-5245eb2bf308`，其后进入上述de976启动。用户随后明确确认“有，我又重启过一次”，与人工再次启动的记录相符；不据此认定系统异常自动重启。没有guard超时还原记录，last_kmsg不存在；未取得每次按键的精确时刻或内核原因产物，不额外断言原厂有两阶段启动机制。

完整断电冷启动、长期行驶稳定性及最初偶发CarPlay断联根因仍未证明；5GHz本次通过不等于原偶发故障彻底解决。手动工具的最终恢复/重启端到端验收尚未执行，自动测试未点最终正按钮；不能把UI取消测试或宿主状态测试写成该端到端动作已通过。

最后现场状态：08:45调试通道掉线。08:48中转ECS精确身份/Running/Agent在线已复核，CloudAssistant只读Success/0/Dropped0证实车机reverse15556不存在。用户随后明确“已离车或车机已关机”，已停止现场实体操作，不再要求本轮重连。原厂5GHz及4G验证是此前已取得的事实，离车后状态未重新核验。恢复工具Gate1通过，Gate2为recapture：ADB点击后的所谓确认截图实际仍为主页，用户取消测试待下次在车旁补证，不记交互通过。
