# 1.2.4 候选：导航共存与 Host＋SDP

用户要求导航与音乐同时播放、互不主动压低；有线准备改为Host＋SDP，不再使用CDP增强充电模式。SDP仍保留标准USB供电，用户已确认这一含义。

## 音频边界

仍使用原厂媒体23、导航11及独立焦点，保留导航单独音量控制。旧实现收到CAN_DUCK即将媒体AudioTrack增益降为0.2；新增回归先通过生产AudioFocusCoordinator和平台焦点回调复现该结果，再修正。

本应用持有导航lease时，媒体的CAN_DUCK回调保持已有gain；不会将已经由其他事件降低或静音的音乐抬高。导航之外的CAN_DUCK仍保留原降幅，LOSS与LOSS_TRANSIENT仍静音，迟到的旧lease仍拒绝。覆盖媒体先起、导航先起后媒体新建/重开、外部中断、已有降音及旧回调等六项回归。

平台回调没有来源身份，因此整个导航lease存续期间，不能区分另一个外部CAN_DUCK来源；导航失焦但尚未释放时也有此限制。不能将该策略描述为已经识别全部外部提示音来源。主机测试不替代OEM HAL/iPhone和真实听感；两个启动顺序及电话/系统中断的实车范围分别记录。

## USB 边界

正常准备目标改为Host＋SDP。空恢复在prepare后已经是SDP，仅执行原有有界供电恢复与观察，不再临时往返CDP。角色先到Host，再核验SDP；不修改原厂启动配置、persist或过流保护。

首次及Host等待后的两次快照均保留活动配置6。未知/非目标的CDP占用保持原状；只有已确认的直接05ac:12a8配置2枚举允许转为SDP。识别器复用既有唯一设备号和配置检查，boot-role特定role=-1/CDP eligibility保持不变。失败准备仍可恢复原有CDP等旧状态，因此这里的承诺是“正常准备目标为SDP”，不是所有失败回滚路径都禁止写CDP。

已用新增时序回归复现并修正Host等待期间cfg6/CDP到达被重置、未知CDP设备被改模式的边界。现有SDP枚举、硬件故障、取消、租约、原有guard清理及只读保护继续使用既有规则。

## 验证状态

候选versionCode36 / 1.2.4-USB-TEST，[下载APK](https://meice-test.oss-cn-shanghai.aliyuncs.com/geely/apk/DiPlay-8600-nonduck-SDP-1.2.4-20261127-f36073532aef.apk)。大小2,810,007字节，SHA-256为 `f36073532aef7a1f8ab7a2a0c7fd40b6b0033a84e6e64de1498e4dd9bfa94beb`。OSS上传及匿名完整下载均200，大小/hash一致。

最终构建build-v36-final.log成功，shared869项（3跳过）、common189项零失败，Lint零错误/6警告。helper使用实际API18 stubs重新编译，主APK和helper均DEX035，同签名v1升级、原生媒体库一致、无认证/固件载荷与主APK裁剪校验通过。两项行为回归先RED4再GREEN，枚举保留边界另先RED2再GREEN；独立复核无剩余静态阻断。

11月27日23:58车机ADB离线，电脑loopback隧道仍在但远端转发Connection refused；仅执行有界断开重连，未安装36。车机下载命令未开始实际传输，当前仍为35/1.2.3。本轮Host＋SDP/iPhone枚举、两种音频启动顺序的实际增益/听感、电话/系统中断恢复，以及USB重连/长测均待现场验证，不能将构建和主机回归替代装车验收。

原始证据在工作区外D:/geely/output/nonduck-sdp-20261127/，不上传日志或认证材料。
