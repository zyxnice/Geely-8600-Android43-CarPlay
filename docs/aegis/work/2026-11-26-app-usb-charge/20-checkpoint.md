# 当前续接状态

后续20:16装车33成功，但初始重新枚举未通过；独立探针另见pin_fault过流关断，已停App、卸载探针并在用户拔线后空口复位一次。34/1.2.2补修Runtime对已枚举SDP设备的保留，1039项零失败（3跳过）、Lint零错误（6警告），APK7f9819185a52已上传并匿名校验。20:42前后ADB离线，34下载安装尚未执行；车上仍33，长测未开始。最新续接载体为D:/geely/output/usb-vehicle-test-20261126/checkpoint.md，旧段落为本轮装车前交付历史。

目标为完成DiPlay应用内USB修复候选、APK与OSS交付。用户允许修改原厂运行配置，无需再次询问；今天不连接/安装车机，不依赖用户配合。基线为release/h53-cap520-nolog、7a9edf4，原始工作区干净。

已完成现场证据归因、应用代码实现及只读独立复核。实际策略见docs/USB-APP-CHARGE-GUARD-20261126.md与ADR-0013。覆盖前原始sysfs FD读真实模式；鉴权socket拥有只读模式覆盖；启动私有lease/绝对deadline/pending socket和handoff互斥；STOPPED需确认卸载；命令超时/输出异常必须先回收child再退singleton；挂载前确定system_server并验证其与App的视图。空发现每实例仅一次SDP+500ms供电恢复，各观察点验证状态，实际power文本包含normal, power off。旧ODEX候选留在output中，不参与APK。

验证已完成两轮完整构建与回归：shared846项（3跳过）、common189项，零失败；Lint零Error/Fatal、6个既有警告。41项定向检查含真实子进程回收、startup竞争、模式/枚举/故障及恢复。helper实际API18编译通过。当前APK校验脚本通过版本33/1.2.1-USB-TEST、v1同签名、单DEX035、helper DEX035、原生媒体库与已装1.2逐字节相同、无认证或固件载荷、主APK日志裁剪。

最后补强：RuntimeHelper旧watchdog不得在cleanupIdle子进程未回收时halt。已移至清理后启动，清理前后检查原始lease与deadline，不重置六秒写入预算。修正后最终完整构建成功，完整1035项零失败（3跳过）、Lint零错误（6警告）及APK校验重新通过。输出D:/geely/output/app-usb-charge-20261126/final-build.log。

最终APK为DiPlay-8600-USB-app-fix-1.2.1-20261126-807087316042.apk，2,808,353字节，SHA256为807087316042f46432e98fdc878d8ff31c131ad9be9b5524757df17cd52d82b9。已上传meice-test/geely/apk/同名对象，上传200、匿名完整下载200且hash一致。URL与收据见docs/USB-APP-CHARGE-GUARD-20261126.md和output同目录oss-upload-receipt.json。凭据仅从info/services/oss.md直接引用CSV内存读取；没有修改桶配置、覆盖旧对象、上传日志或认证资产。代码与交付说明留在当前分支，本地提交收尾，不推送。余下仅实车验收。

实车未覆盖：原始FD seek/show、挂载传播和卸载、原厂EROFS反应、App/helper异常退出、超过十分钟及多次重连。内核阻塞child会使root owner继续占用；App超时不代表root已退出。当前只交付候选，不声明实际故障已经解决。
