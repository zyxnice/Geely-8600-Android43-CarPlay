# 41 / 1.2.9-INPLACE 实车问题修复候选

2026-11-30 实装40已经真实提交USB MAIN首帧，但随后首帧门禁隐藏原车栏使窗口1920x590变为1920x720，applyDisplaySize按超出启动窗口处理并重建刚建立的WIRED连接。后续另有NCM OUT启动15秒超时及charge_guard_enumeration，不能合并成同一根因，也不能据此宣称历史runtime_no_verified_response已修复。

41在原有Host显示协商入口按最终投屏尺寸创建画面及会话窗口容量，不提前改变首页或原车栏。API18沿用最终全屏策略，现代系统仅当上下栏均配置隐藏时预留全屏；实际窗口与物理显示同宽时采用getRealSize高度，窄窗口保留原有尺寸。全宽但临时缩短的窗口也将预留完整投屏画布，通过既有等比适配显示。旋转与用户显式修改隐藏栏配置仍按原有displayLayoutChanged重建。首帧、前后台、手动留首页与选机/设置遮挡门禁保持原逻辑。USB模式、超时、charge guard、音频、原生库均未修改。

40同时修正了可见DiPlayConnectionView左栏仍指向旧DiPlayActivity的问题；实际按钮回归保留。39/40的构建成功和部分截图不代表完整右卡或USB验收通过。

## 验证及交付边界

CarPlayHostDisplaySizeTest先复现590高协商错误，再验证最终720画面及590/720显示切换不增加restartGeneration；同时保留窄窗口、相机窗口、实际旋转、显式栏配置、缩放画布及触控适配回归。初次测试环境缺少airPlayIdentity，补齐后取得真正断言失败，未将环境错误当成行为复现。

Windows构建使用stage B、LOG及任务归档../output/inplace41-vehicle-20261130/geely-inplace-version.init.gradle覆盖版本41/1.2.9-INPLACE；默认构建身份不代表本候选。验证原签名、API18、DEX035/helper、16个SO字节一致、无认证/固件载荷，上传唯一OSS对象后重新匿名完整下载核SHA。实际结果见该目录windows-validation-summary.json、apk-verification.json及oss-upload-receipt.json。

当前实车仍安装40；ADB离线，正等待用户确认ConnectBot恢复。41的API18物理显示报告、首帧后的Surface适配、实际画面/触控/声音、右卡受控前后截图以及USB重连/持续稳定性均待实车验证。全量主机检查不替代上述验收。Claude另对新日志进行只读独立复核，不能将尚未返回的意见写成已通过。


## 43 / 1.2.11-INPLACE 卡片对齐

用户确认独立样式稿后，移除42版只设INVISIBLE的标题占位。宽屏左侧USB顶边与右侧主卡顶边对齐，Wi-Fi底边与主卡底边对齐；两张传输卡等高（仅允许整数像素分配的1px差异），保留12dp中间间距。沿用现有卡片、选中状态、图标、文字居中及连接动作，不调整右侧主卡。紧凑屏继续使用原有布局策略，但不再创建该标题。

DiPlayConnectionViewTest在两种宽屏视口通过真实measure/layout检查上下边缘、等高、间距及按钮可达性；旧代码先因USB顶边67而主卡顶边16失败，再移除占位。启动回归改为要求标题节点不存在。构建使用stage B、LOG及../output/inplace43-alignment-20261130/geely-inplace-version.init.gradle设置43/1.2.11-INPLACE，原API18/DEX035/helper/签名/native16一致门禁继续保留。构建与OSS回执位于该任务目录，实际安装和布局截图需以相应实车证据为准，不能用样式稿替代。
