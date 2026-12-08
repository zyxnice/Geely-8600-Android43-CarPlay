# 热点恢复操作页

模式 Operate。车主停稳后使用，屏幕固定在车机横向显示；沿用Android4.3原生Holo暗色控件，避免夜间白屏，不引入新主题库。

## Direction contract

THESIS：让用户明确恢复的是Wi-Fi 2.4GHz，且确认后车机将重启。
OWN-WORLD：原生Android Holo暗色背景/正文/按钮，字体用系统sans，20sp正文、26sp标题，按钮最小64dp，16dp间隔；不强套iOS控件。
STORY：读懂SIM不变→选恢复→确认已停车/重启，或取消/返回。
FIRST VIEWPORT：单列ScrollView，24dp边距；标题、两段短说明、恢复按钮、返回按钮、状态反馈；窄屏和大字可滚动。
FORM：明确单项维护任务，seed: none (pinned)，用户原话“让我能够手动把它切回”。
FINISH：unreviewed and undocumented is unfinished; this build ends with the finish review, the verdict, DESIGN.md, and every shipping raster carrying its provenance

无动画、无新增栅格图片，icon XML复用平台drawable；状态文字与按钮禁用共同反馈。Gate1原型曾只预览，现version2/1.0已接固定OEM桥：启动仅做只读UID0/readiness探针，最终确认才调用恢复。当前主页及本地服务已实车验证，确认框/取消交互因调试掉线仍待Gate2补证；没有实际触发恢复。该工具只支持此车机，不扩大到手机/平板。
