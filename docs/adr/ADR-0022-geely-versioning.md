# ADR-0022：8600 应用使用四段版本号

状态 Accepted，2026-12-12。

## 上下文

59 的原发布标签为 `v1.2.0`，车机显示 `1.2.26-AUDIO`。此前按构建号维护 Gradle 初始化脚本。未传脚本时，同一份源码可能生成版本码 30 的包。

## 决策

采用[四段编号方式](https://vergil-project.github.io/vergil-tooling/dev/standards/versioning-application/)。前三段借用[语义化版本](https://semver.org/lang/zh-CN/)的主、次、修订含义。第四段为持续递增的 Android 构建号，属于项目约定。新 `geelyUsb` 构建使用[一个版本文件](../../mobile/geely-version.txt)，按 [Android 版本规则](https://developer.android.com/studio/publish/versioning)分别提供可读的版本名和整数版本码。

## 后果

从 60 起，版本名、标签数字部分和发布文件名使用同一四段号。Gradle 校验格式和范围，维护者在[发布前](../RELEASING.md)核对已分配的最大构建号。并行开发时必须避免重复分配。历史正式版 59 统一标作 `1.2.0.59`，保留原签名、哈希、标签及下载地址。复现历史版本须使用对应提交。

## 备选方案

- 继续为每版添加初始化脚本需要同时管理文件名、版本名和版本码，遗漏参数会打出旧版标识。
- 按本机编译次数自动加一会让不同电脑产生冲突，重复编译也难以保持版本一致。
- 重新签发 59 会改变文件哈希，现有安装者难以区分同一构建号下的两个文件。
