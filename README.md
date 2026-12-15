<div align="center">

# BiliEnhance · 哔哩增强

在哔哩哔哩 Android 客户端里搜索番剧、选择播放源、接着上次的进度看。

[![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84)](#兼容性) [![LSPosed](https://img.shields.io/badge/LSPosed-API%2082%2B-5261AB)](#安装与启用) [![Bilibili](https://img.shields.io/badge/哔哩哔哩-8.98.0-FB7299)](#兼容性) [![License](https://img.shields.io/badge/License-AGPL--3.0-2563EB)](LICENSE)

[下载最新版](https://github.com/luckylca/BiliEnhance/releases/latest) · [安装与启用](#安装与启用) · [使用指南](#使用指南) · [从源码构建](#从源码构建) · [反馈问题](https://github.com/luckylca/BiliEnhance/issues)

</div>

BiliEnhance 是一个独立的 LSPosed 模块，面向哔哩哔哩 Android 客户端。你可以单独使用离线缓存增强，也可以从客户端的搜索页进入第三方番剧，在熟悉的详情页里选集、切换线路和管理追番。

## 功能一览

| 功能 | 在哪里使用 | 能做什么 |
| --- | --- | --- |
| 缓存增强 | 模块设置 → B 站缓存增强 | 调整同时缓存的任务数，管理下载队列 |
| 番剧搜索 | B 站搜索 → 第三方番剧 | 查看匹配的作品、剧集、制作信息和关联系列 |
| 多源播放 | 番剧详情 → 数据源 | 自动选源，手动切换站点或线路，按集记忆播放进度 |
| 弹幕与评论 | 播放器和评论区 | 阅读匹配剧集的弹幕和第三方短评，支持配置弹弹play 补充弹幕 |
| 收藏与追番 | 番剧详情 → 收藏或追番 | 在本机保存第三方条目，从对应列表返回详情 |
| 第三方离线缓存 | 番剧详情 → 缓存 | 选择剧集，在缓存管理页查看任务和播放本地文件，仍在实验中 |

## 兼容性

- **目标客户端**　哔哩哔哩 Android 国内版 `8.98.0`（`8980200`），包名 `tv.danmaku.bili`。其他版本的内部接口可能有变化，尚未验证。
- **模块环境**　最低安装要求为 Android 8.0（API 26），需要能正常加载传统 Xposed API 82 的 LSPosed 环境。最低安装版本不代表所有系统版本均已实测。
- **当前限制**　部分线路会长时间缓冲，搜索有结果也可能无法播放。第三方整集下载和断网回放仍需进一步验证。

## 安装与启用

1. 从 [Releases](https://github.com/luckylca/BiliEnhance/releases/latest) 的 Assets 下载并安装 `BiliEnhance-v版本号.apk`。
2. 在 LSPosed 管理器中启用 **BiliEnhance**，作用域仅勾选 **哔哩哔哩**（`tv.danmaku.bili`）。
3. 打开一次 BiliEnhance，确认模块设置可以正常显示。按需调整缓存并发数或配置弹幕源。
4. 强行停止哔哩哔哩，再重新打开。更新模块或更改缓存增强开关后也请执行这一步。

> **旧版用户请先停用旧模块。** 从 `0.1.0` 起，应用 ID 改为 `io.github.luckylca.bilienhance`。新旧包可以共存，请只启用其中一个。旧版的设置、收藏和缓存不会自动迁移，请保留需要的旧数据。调试包与正式包签名不同，无法直接相互覆盖。

## 使用指南

### 第一次看番

在哔哩哔哩搜索作品名，切换到「第三方番剧」，点开卡片并选集。模块会优先尝试记住的来源。想切换清晰度、字幕或线路时，打开「数据源」查看当前候选，选择同一集的其他版本。

### 找不到作品或播放卡顿

- **没有第三方番剧入口**　检查客户端版本、LSPosed 作用域，并确认哔哩哔哩已完整重启。
- **提示无法连接目录**　先打开 BiliEnhance，再返回搜索页重试。可在模块设置中点「同步 Animeko 源」，查看订阅变化和本机适配情况。
- **已经出画面但反复缓冲**　在「数据源」中切换线路。若同一集的多条线路都失败，请记录来源名称、集数和失败阶段，便于复现。
- **没有补充弹幕**　Animeko 弹幕默认启用。使用弹弹play 时，请在「弹幕源」填写为本应用申请的 AppId 和 AppSecret。无需将密钥写入源码。

### 数据与隐私

第三方收藏和追番保存在本机，不会同步到 B 站账号。第三方评论与弹幕只读。目录查询、搜源和媒体请求由独立的 `:catalog` 进程处理，外部来源会收到完成请求所需的关键词、作品信息和网络连接信息。模块不向这些来源转交 B 站账号凭据。使用 BT 来源时，其他节点可能看到你的网络地址。

## 从源码构建

准备 JDK 21、Android SDK Platform 36，配置 `JAVA_HOME` 和 `ANDROID_HOME`。仓库包含 Gradle Wrapper 和所需的上游源码子集，常规构建无需另行克隆 Animeko。

```sh
git clone https://github.com/luckylca/BiliEnhance.git
cd BiliEnhance
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Windows PowerShell 下在工程根目录运行

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

- 调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。
- 单元测试报告位于 `app/build/reports/tests/testDebugUnitTest/index.html`。真机播放和 LSPosed 加载需要另行验证。

提交 [Issue](https://github.com/luckylca/BiliEnhance/issues) 时，请附上系统、模块和哔哩哔哩版本，以及复现步骤、预期行为和实际结果。请先移除账号信息、设备序列号、密钥、Cookie 和带签名的媒体链接。

正式版通过 [GitHub Actions 发版流程](docs/releasing.md) 构建并签名。

## 开源许可与致谢

BiliEnhance 采用 [GNU Affero General Public License v3.0](LICENSE)（`AGPL-3.0-only`）。分发修改版时请保留版权和许可声明，并按许可证要求提供对应源码。通过网络向用户提供修改版交互服务时，请遵守第 13 条的源码提供要求。

感谢 [OpenAni / Animeko](https://github.com/open-ani/animeko) 的贡献者。本项目复用了部分搜索与匹配逻辑，并适配了 HLS 处理代码。具体改动、原始文件和校验值见[搜源核心说明](third_party/animeko-source-core/README.md)、[导入记录](third_party/animeko-source-core/provenance.json)和 [HLS 署名](third_party/animeko/NOTICE.md)。其他依赖及第三方数据保留各自的许可和使用条款。

本项目与哔哩哔哩及各内容提供方无官方关联。请仅访问、播放和缓存你有权使用的内容。
