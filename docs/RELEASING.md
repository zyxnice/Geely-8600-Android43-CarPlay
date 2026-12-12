# 发布 DiPlay 8600

[构建](BUILD.md) · [测试](TESTING.md) · [下载页](DOWNLOADS.md) · [更新日志](../CHANGELOG.md) · [GitHub Releases](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases)

## 版本与附件

正式版和面向车主的测试版通过 GitHub Releases 分发。临时车测可用项目镜像。已有可用的 GitHub 附件时，下载页优先指向该附件。APK 和签名材料不进 Git。

| 类型 | 标签示例 | 发布设置 |
| --- | --- | --- |
| 正式版 | `v1.2.0` | 维护者确认发布范围和实车结果后，再决定是否设为 Latest |
| 测试版 | `v主.次.修订-功能名.版本码` | 选择 **Set as a pre-release**，保留原来的 Latest |
| 本地实验 | 无 | 只记录构建与验证结果，不为每次编译创建 Release |

正式版标签使用 `v主.次.修订`，独立于 APK 内部版本。1.2 正式版的标签为 `v1.2.0`，沿用 `1.2.26-AUDIO`、`versionCode 59` 的原始签名包。新预发布标签中的功能名用小写。判断 Android 升级顺序以版本码为准，同一版本码下用文件哈希区分成品。历史标签保持原样。导航兼容服务沿用独立标签和包名。

新发布只附两个文件。用 `DiPlay-8600-<标签>.apk` 命名已签名成品，例如 `DiPlay-8600-v1.2.0.apk`。`SHA256SUMS.txt` 用小写 SHA-256、两个空格、附件完整文件名和换行。校验清单必须匹配发布时的文件名。原包只改文件名，不重签、不重打包。

## 发布前

1. 按[构建说明](BUILD.md)锁定构建提交、版本脚本和产物，核对版本码、版本名、包名、minSdk、DEX、签名和认证边界。记录主机结果、实车结果和未验证项。合并说明文档后的分支头可能晚于构建提交。
2. 从原始回执核对 APK 大小和完整 SHA-256。用 `apksigner verify --verbose --print-certs --min-sdk-version 18` 检查目标 APK，确认 v1/v2 和签名证书。排除认证材料、密钥、日志及个人信息。执行 `python scripts/check_public_tree.py` 检查待提交的源码树。
3. 在仓库外新建独立目录。将确认过的 APK 复制为最终文件名，在该目录执行下列 PowerShell 命令。替换示例文件名，已存在清单时先核对来源。

```powershell
$apk = Get-Item -LiteralPath '.\DiPlay-8600-v1.2.0.apk'
$hash = (Get-FileHash -LiteralPath $apk.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
"$hash  $($apk.Name)" | Out-File -LiteralPath './SHA256SUMS.txt' -Encoding ascii -NoClobber
```

## 创建与复核

1. 获得对应的发布授权后，在目标仓库创建草稿。核对标签未被占用，目标指向实际构建源码的完整提交。无法确认对应源码的快照只保留记录，例如 [55](RELEASE-55-20261211.md)。
2. 上传 APK 和校验清单，核对两个附件的名称、字节数和摘要。使用下方模板写清范围。按[GitHub 发布说明](https://docs.github.com/en/repositories/releasing-projects-on-github/managing-releases-in-a-repository)设置预发布标记。通过 API 创建测试版时显式指定 `prerelease=true`、`make_latest=false`。
3. 发布后从公开链接匿名完整下载两个附件，核对清单、文件名、大小、SHA-256 和签名。核对标签实际提交和 [Latest](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/latest) 指向。验证失败先停止切换下载入口，保留原有可用链接。
4. 核验通过后更新[下载页](DOWNLOADS.md)和对应版本说明，再同步首页、更新日志、AI 指南、安装、构建和车测清单。只有现场证据有变化时才更新[实车记录](GEELY-8600-STATUS.md)。保留历史标签，修订成品使用新版本和新标签。
5. 正式版发布后，检查 GitHub 仓库右侧的 About 简介、首页、Latest 和 AI 安装链接是否指向同一版本。简介独立于 Git 提交，取得授权后单独更新，并从公开页面复核。若复用早期版本名，列出新旧版本码以便区分。同步仍在使用的离线指南和文件清单。
6. 已有 OSS 链接迁移时，按完整 SHA-256 比对同一文件。源文件失效且无匹配的公开附件时，标注核查日期和状态，不把其他版本挂在原下载名下。历史证据与原文件按原授权范围保留。

## 发布说明模板

```markdown
## 适用范围
车型、固件、版本名与版本码、正式或测试状态、认证前提。

## 主要变化
从上一版本升级后，用户能看到哪些变化。

## 安装与校验
附件名、字节数、SHA-256、签名证书摘要、源码提交及安装指南。

## 验证与已知问题
分别列出主机、模拟器、实车验证结果，说明未测场景和回退限制。
```
