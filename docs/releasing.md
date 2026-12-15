# 通过 GitHub Actions 发版

## 每次发布

1. 在 `app/build.gradle.kts` 修改 `versionName`，并递增 `versionCode`。例如从 `0.1.0` / `1` 升级到 `0.1.1` / `2`。
2. 添加 `docs/releases/0.1.1.md`，写明改动、兼容版本、已知问题和对应源码。提交并推送到 `main`。
3. 打开 [Publish Android release](https://github.com/luckylca/BiliEnhance/actions/workflows/release.yml)，点 **Run workflow**，选择 `main`，再点 **Run workflow**。无需预先创建标签。
4. 检查 `build` 和 `publish` 均成功，再在 [Releases](https://github.com/luckylca/BiliEnhance/releases) 核对标签、APK 和 SHA-256 文件。发布过程中请避免更新 `main`。已有同名标签时流程会停止，请先检查此前的发布结果。

普通推送不会发版。构建任务使用 JDK 21 和 Android SDK 36，运行 JVM 测试，打包未签名 APK。单独的发布任务从 `release` 环境读取签名材料，校验签名证书，然后用内置的 `GITHUB_TOKEN` 为该次构建的提交创建标签和 Release。

## 首次设置或恢复

- 在 **Settings → Actions → General** 启用 GitHub Actions，并允许 GitHub 官方 Actions。工作流默认只读，仅 `publish` 请求 `contents: write`，无需个人访问令牌。
- 在 **Settings → Environments** 创建 `release`，Deployment branches and tags 选 **Selected branches and tags**，只添加 `main` 分支。请限制可修改 `main` 和工作流的人员。
- 在该环境的 **Environment secrets** 中配置 `RELEASE_KEYSTORE_BASE64`（PKCS#12 文件的单行 Base64）和 `RELEASE_STORE_PASSWORD`（密钥和密钥库共用的密码）。签名别名为 `bilienhance`。恢复时请使用原密钥，切勿把密钥或密码提交到 Git。
- 正式版签名证书 SHA-256 为 `a12806b7a9dee710260568e9444497247890d9abf9018c92a15ea814e80feb16`。可执行 `apksigner verify --print-certs 文件名.apk` 核对。更换签名会影响 Android 覆盖升级。

GitHub 环境密钥写入后无法直接读回。请在独立的安全位置备份签名文件及密码。
