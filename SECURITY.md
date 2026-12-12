# Credentials and release packaging

[星越 8600 的 1.2.0.59 正式版](docs/RELEASE-59-20261212.md)不含独立认证材料。安装前请按[安装指南](docs/AI-INSTALL.md)核验来源、文件哈希和签名。已有认证的车机保留数据升级，不导出或转交私钥、认证与配对记录。

## 历史预览包

An earlier preview APK bundled the experimental accessory certificate and matching key described in docs/THIRD_PARTY_NOTICES.md. Anyone with the APK can extract them. Local compilation, Git history removal and obfuscation do not make a bundled shared key confidential or revoke previous copies.

The public Git tree and corresponding source archive exclude accessory keys and Android release-signing secrets. CI checks reject credential containers and private-key blocks in tracked files. Synthetic test identities are generated at runtime. Source builds have no automatic private-asset import; release packaging requires an explicit local directory and permits only the two expected runtime files.

The Android APK-signing key is separate, stays local and is never bundled in the APK. Current acceptance of the experimental accessory identity does not establish Apple certification or guarantee future compatibility.

Review diagnostic reports before posting. Never include credentials or pairing records in public issues. Use GitHub private vulnerability reporting for sensitive findings.
