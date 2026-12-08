# 原厂热点永久5GHz设置 — 唯一实现续接

目标：用户已批准App设置增加显式永久启用5GHz/恢复原厂2.4GHz。2026-12-08用户指定原会话最新Apple UI；视觉基线75bb14d，统一集成base cdaf9a1（父857566+75bb）。不复活每次连接CSA。

当前授权：用户暂不能确认Mac开机联网，明确“先准备代码”。Mac SSH/Tailscale离线，已停止重试；根线程明确当前Windows业务树作为prepared源码权威，待Mac恢复通过Git bundle同步。Mac旧任务树只到857+CHECKPOINT，未成功落本组件。

已实际落地：Java差分/状态协议/API18 root helper/单飞桥/root事务、新Apple UI连接设置分组、确认生命周期门禁。当前待最终复验/独立审查，不是实车已验收版本。

架构：设置只在用户有效停车确认后发固定动作；磁盘/启动事务/RF分别实读。原件0159与候选8f3d完整SHA锁定，无OEM二进制入Git；root稳定备份、先arm后换netd、原子替换、read-only收尾。无网络ACK、无自动连接切频。

已按根因修复：终态先于撤hook持久化，终态重入cleanup；失败回退同样先写终态。受信manual恢复意图可重入，不把尚未restore_pair的manual-restored误当完成。恢复能力实读脚本/备份/锁，不只依赖旧APK.ready。Bridge中断撤销租约但保留flight到真实Binder返回。同boot晚写未知锁不回收；API18 Process.destroy可能SIGKILL，不声称必经trap。新增canReboot实读能力，与普通disk/RF差异分开。

UI：已按最新SPEC接入DiPlayGroup/DiPlayRow/DiPlayNavRow，保留simpleMode默认true和glass/Back。旧暗青Gate1作废；最新75bb原型独立Gate1 Pass（HTML ebc3e98680a2、18图）。原生App Gate2未执行。状态原位更新，不为刷新重建整页或抢焦点；读取与写入文案分开。确认前取消/失活无动作，确认后事务使用applicationContext。

已执行证据（2026-12-08 Windows prepared）：
- API18 bootstrap编译、新独立helper DEX035打包通过。
- 首轮全量shared958项/common448项零失败/错误，分别6/30个既有跳过；新增Policy14/Bridge3/Consent7共24项全通过且无跳过。
- WSL root真实临时文件/权限/短写/硬链接/rename/并发锁/finalize故障17项，加实际恢复状态流13项全通过。覆盖manual intent候选残留、ORIG孤立元数据不remount、恢复再enable、实际reboot能力、普通/换行df及REBOOT请求marker；不代表Android mount/init/reboot/RF。
- 独立审查用真实0159原件运行Java变换，候选8f3d/逆变换/幂等逐字节通过；不把旧90项基线当新组件验证。
- 真实差分已新增可复用verify_app_patch.py并执行：输入只读、精确131差分、8f3d/逆变换/双幂等/损坏拒绝通过。
- 完整prepared-stock5g-full.log退出0（3m1s）。marker闭环后的prepared-stock5g-final-build.log全量common448仍通过，但shared旧GeelyForensicsCaptureTest.startRunsTheCheckThenTheDetachedLaunch偶发expectLAUNCHED/actualSKIPPED:bridge_busy，退出1；已保存失败XML及第二轮全量统计，不改旧取证源码/测试。
- 只针对旧Capture11（跳2）和新Policy14/Bridge3/Consent7窄重跑、Lint/assemble：prepared-stock5g-affected-checks.log退出0（5s）；不是最后一次全量全绿。Lint0Error/6既有Warning。
- WSL最终prepared-stock5g-wsl-final.log，Java实际原件prepared-stock5g-java-patch.log；早期core/UI切片日志仅历史。

当前生产源码已freeze：maintenance SHA203da2bcbd89d6a99ca7e77fe788869f6107dcbc7f2ff1e3edca5b96f15d7f14，Assets常量一致。新Java模型字段/复杂规则已逐项说明，多语句/注解排版集中完成。最终APK47为6615412B，SHA30fe5f2d81ad9c8fd1ab83598f536d561f8dd586516ce2fab5ce472555bb6a39；旧766c中间产物废止。

独立实际diff审查R3已关闭全部阻断，20核心文件聚合16bdb918e8bc6b3ad8ad984075dbe9793f2ce1ff6b63b6f9677105c8588896f6。审查者独立WSL17+13、真实原件Java、API18bootstrap、资产hash及四例进程实验通过；仅代码/宿主范围，报告由根线程保留。

未完成：最终marker绑定的47 APK/78旧保护资产/API18后DEX独立核验及prepared本地提交/bundle（由根线程统一做，不由实现者暂存）。既有forensics测试时序波动已记录，不扩范围修复。原生UI、OEM写入、新启动与失败恢复、长期稳定性待停车现场。

下一步：根线程最终验包 -> prepared提交/bundle -> 待用户停车安排原生Gate2。无装车、发布、Git push或OSS。

## 根线程交付收尾

上述“待最终复核”为实现者冻结时记录，现已完成以下独立复核：

- shared单独完整复跑958项，0失败/0错误、6项既有跳过，BUILD SUCCESSFUL；common完整448项0失败/0错误、30项既有跳过沿用已保存第二轮全量结果。中间旧取证用例失败XML与窄回归证据保留，未改旧业务或测试。
- 最终47 APK为6,615,412字节，SHA-256 30fe5f2d81ad9c8fd1ab83598f536d561f8dd586516ce2fab5ce472555bb6a39。独立验证v1/v2同签名、API18/DEX035、78项旧保护资产不变、新增4资产及源码脚本内嵌SHA一致；helper/app实际DEX分别检查123/150项平台引用通过。
- 最新75bb原型独立Gate1通过；实际源码R3无未关闭P1/P2，核心20文件聚合16bdb918e8bc6b3ad8ad984075dbe9793f2ce1ff6b63b6f9677105c8588896f6保持不变。仅本节及交付文档追加根线程结果。

根线程继续仅暂存已核验23文件、本地提交并准备源码包/Git bundle及APK副本；最终提交与文件SHA在仓库外唯一handoff-status.json和交付receipt记录，避免自引用。安装包由相同冻结业务源码在本地提交前构建，提交后不因仅文档变化重建。

剩余：Mac恢复后显式同步源码；停车就绪后执行原生UI Gate2、实际OEM写入/启动/本地失败恢复及CarPlay验收。当前用户范围为“先准备代码”，无车辆操作、远程推送、OSS或发布；不自动重启旧Mac CLI。

## 2026-12-08 停车装车续接

用户已另行授权推送/OSS及停车装机，实际HEAD b4782f1（48缓存修复）已推送同一功能分支，47/48均独立对象保留。45原APK已保留车机及Windows完整副本；47、48覆盖均保留UID10036/数据目录，netd8f3d与hook70c427、boot56f68504不变；用户确认47 CarPlay音画触控正常。

47实车揭示私有dalvik-cache遗漏，48补齐并实际进入helper main；进一步真实STATUS trace证实旧BusyBox缺stat、shell缺裸printf，Linux3.0无ns/mnt导出。49适配在本组件，生产payload冻结SHA22234337cd60e5117771792830529a25d1ac3f23d3edae6177dcf06a3fab67ac。metadata完整失败传播、逐位mode/owner/nlink，受控RW回退重入、同挂载key、双侧RW copy/rename前门禁及RO收尾；ADR-0018已补充，不伪称整namespace相同。独立审查R1所见两项阻断均在R3关闭，审查者独立59项WSL根测试全过；transaction17/state13也通过。fixtures只模拟OS挂载边界，文件/权限/硬链接/rename是真实宿主操作。

2223真实车机只读脚本STATUS返回committed、readonly1、149l0xd897/ap1/up1，canRestore1/canEnable0/canReboot0；无system写、无切频、无重启。49完整重建与精确APK门禁由根线程收尾，最终APK/提交/OSS/正式App界面和取消/Back验收写入任务唯一handoff-status.json所指现场receipt。未做真实恢复2.4/重启/故障恢复，不扩写为全链路通过。用户已确认可继续停车10–15分钟。
