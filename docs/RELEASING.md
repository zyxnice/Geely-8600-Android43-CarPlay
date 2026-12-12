# 发布 DiPlay 8600

[构建](BUILD.md) · [测试](TESTING.md) · [下载页](DOWNLOADS.md) · [更新日志](../CHANGELOG.md) · [GitHub Releases](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases)

## 四段版本号

统一写成 **主版本.次版本.修订号.构建号**。例如 `1.2.0.59` 是 1.2 系列的首次正式发布，构建号为 59。四段均用十进制数字，无前导零。

| 变更 | 版本示例 | 规则 |
| --- | --- | --- |
| 同一版本重新出包 | `1.2.0.60` | 前三段不变，分配新的构建号 |
| 兼容性修复 | `1.2.1.61` | 修订号加一 |
| 兼容的新功能 | `1.3.0.62` | 次版本加一，修订号归零 |
| 不兼容的重大变更 | `2.0.0.63` | 主版本加一，次版本和修订号归零 |

表中数字只举例。**构建号在同一应用包名下持续递增，跨版本不归零。** 分配前核对正式版、预发布、临时车测和并行分支已分配的最大值。只改文档、重复本地编译或将原测试包原样转正时不增加构建号。分发过的 APK 如有任何字节变化，必须使用新的构建号。

从构建 60 起，只改 [mobile/geely-version.txt](../mobile/geely-version.txt)。Gradle 将完整数字写入 `versionName`，第四段写入 `versionCode`。比较升级顺序时用版本码数值。功能代号写入更新日志，测试状态由 GitHub Pre-release 标记表达。规则依据见 [ADR-0022](adr/ADR-0022-geely-versioning.md)。

**历史例外**　[1.2.0.59](RELEASE-59-20261212.md) 已发布，保留标签 `v1.2.0`、附件 `DiPlay-8600-v1.2.0.apk` 和内部版本名 `1.2.26-AUDIO`。核对版本码 59 和完整哈希。历史标签、附件地址以及导航兼容服务的独立版本均保留。

## 标签与附件

新版本的 Git 标签为 `v` 加完整四段号。例：`v1.2.1.61` 对应 `DiPlay-8600-v1.2.1.61.apk` 和 `SHA256SUMS.txt`。正式版和公开预发布均通过 GitHub Releases 分发，临时车测可按项目约定使用镜像。APK 和签名材料不进 Git。

- 正式版核对发布授权和实测范围，明确是否设为 Latest。
- 测试版勾选 **Set as a pre-release**，保留原 Latest。同一 APK 获准转正时沿用同一 Release、标签和附件，仅更新状态及说明。
- 本地实验无需创建 Release。开发分支的版本文件不决定车主应下载哪个版本。

## 发布前

1. 按[构建说明](BUILD.md)锁定构建提交、四段版本号和产物，核对版本码、版本名、包名、minSdk、DEX、签名和认证边界。记录主机结果、实车结果和未验证项。合并说明文档后的分支头可能晚于构建提交。
2. 从原始回执核对 APK 大小和完整 SHA-256。用 `apksigner verify --verbose --print-certs --min-sdk-version 18` 检查目标 APK，确认 v1/v2 和签名证书。排除认证材料、密钥、日志及个人信息。执行 `python scripts/check_public_tree.py` 检查待提交的源码树。
3. 新版在仓库根目录执行以下 PowerShell 命令。先用 `aapt2 dump badging` 核对实际 APK，再检查构建清单并生成附件。输出到仓库同级的全新目录，已有目录会停止操作。

```powershell
$version = (Get-Content -Raw -LiteralPath 'mobile/geely-version.txt').Trim()
$source = 'mobile/build/outputs/apk/geelyUsb'
$info = Get-Content -Raw -LiteralPath "$source/output-metadata.json" | ConvertFrom-Json
$item = $info.elements[0]
if ($info.applicationId -cne 'com.shihab.diplay.repair1.geely8600' -or
    $info.variantName -cne 'geelyUsb' -or $info.elements.Count -ne 1 -or
    $item.versionName -cne $version -or $item.versionCode -ne [int]$version.Split('.')[-1] -or
    $item.outputFile -cne 'mobile-geelyUsb.apk') { throw 'APK metadata mismatch' }
$dest = New-Item -ItemType Directory -Path "../DiPlay-v$version" -ErrorAction Stop
$file = "DiPlay-8600-v$version.apk"
$apk = Copy-Item -LiteralPath "$source/$($item.outputFile)" -Destination (Join-Path $dest.FullName $file) -PassThru -ErrorAction Stop
$hash = (Get-FileHash -LiteralPath $apk.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
"$hash  $file" | Out-File -LiteralPath (Join-Path $dest.FullName 'SHA256SUMS.txt') -Encoding ascii -NoClobber
```

## 创建与复核

1. 获得对应的发布授权后，在目标仓库创建草稿。核对标签未被占用，目标指向实际构建源码的完整提交。无法确认对应源码的快照只保留记录，例如 [55](RELEASE-55-20261211.md)。
2. 上传 APK 和校验清单，核对两个附件的名称、字节数和摘要。使用下方模板写清范围。按[GitHub 发布说明](https://docs.github.com/en/repositories/releasing-projects-on-github/managing-releases-in-a-repository)设置预发布标记。通过 API 创建测试版时显式指定 `prerelease=true`、`make_latest=false`。
3. 发布后从公开链接匿名完整下载两个附件，核对清单、文件名、大小、SHA-256 和签名。核对标签实际提交和 [Latest](https://github.com/zyxnice/Geely-8600-Android43-CarPlay/releases/latest) 指向。验证失败先停止切换下载入口，保留原有可用链接。
4. 核验通过后更新[下载页](DOWNLOADS.md)和对应版本说明，再同步首页、更新日志、AI 指南、安装、构建和车测清单。只有现场证据有变化时才更新[实车记录](GEELY-8600-STATUS.md)。保留历史标签，修订成品使用新版本和新标签。
5. 正式版发布后，检查 GitHub 仓库右侧的 About 简介、首页、Latest 和 AI 安装链接是否指向同一版本。简介独立于 Git 提交，取得授权后单独更新，并从公开页面复核。遇到历史同名包时列出新旧版本码。同步仍在使用的离线指南和文件清单。
6. 已有 OSS 链接迁移时，按完整 SHA-256 比对同一文件。源文件失效且无匹配的公开附件时，标注核查日期和状态，不把其他版本挂在原下载名下。历史证据与原文件按原授权范围保留。

## 发布说明模板

```markdown
## 适用范围
车型、固件、四段版本号、实际版本名与版本码、正式或测试状态、认证前提。

## 主要变化
从上一版本升级后，用户能看到哪些变化。

## 安装与校验
附件名、字节数、SHA-256、签名证书摘要、源码提交及安装指南。

## 验证与已知问题
分别列出主机、模拟器、实车验证结果，说明未测场景和回退限制。
```
