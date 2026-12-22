# 流影 · LiveWall

一个安卓动态壁纸 App。**主要代码由 AI 辅助编写**，作者本人不写代码，本文如实说明。

## 这是什么

把视频或 GIF 设成手机动态壁纸，支持桌面 / 锁屏两处壁纸，支持歌单循环、通知栏控制、悬浮球播放器、锁屏 BGM。

还能**从链接导入视频**：粘贴 B 站 / 抖音 / 快手 / 小红书 / 微博 的分享链接，解析出视频后直接设为壁纸（借用用户自己的平台登录 Cookie 获取视频源）。

## 版本

| 项 | 值 |
| --- | --- |
| 版本 | 3.40.6（versionCode 346） |
| 包名 | `com.baba.livewall` |
| 最低系统 | Android 7.0 (API 24) |
| 目标系统 | Android 15 (API 35) |
| 语言 | Java |
| 代码量 | 36 个源文件，约 984 KB |

APK 见仓库内的 `LiveWall-3.40.6.apk`。

## 关于 AI 编写 —— 如实声明

**本项目的代码主要由 AI 辅助生成**，作者不写代码、不完全理解每一行实现。

这不是免责声明，而是事实交代：

- 代码是真实可编译、可运行的（APK 是实际构建产物）
- 作者负责需求提出、测试、取舍和发布决定
- 代码质量、安全性和实现细节未经专业审计

如果你要复用这份代码，请自己审查后再用。

## 第三方参考与致谢

**链接导入功能的「平台解析思路」参考自开源项目：**

- [云析 YunX](https://github.com/CYQawa/YunX)（AGPL-3.0）

**说明**：仅参考了「如何调用这些平台的公开接口」的思路（各平台 API 端点、参数走向），**没有复制其源代码**。

比对依据：
- YunX 用 Kotlin，本项目用 Java
- YunX 每个平台一个独立 `XxxParser.kt`（`object X : VideoParser` 接口实现），本项目是单个 `LinkImporter.java` 类
- 类名、方法名、数据模型、HTTP 封装层均不相同
- 平台 API 端点是公开的、常识性的第三方接口

因此本项目不构成 YunX 的衍生作品，不适用 AGPL 传染；但仍在此明确署名致谢。

## 隐私说明

- **不采集任何用户数据**，无统计分析、无崩溃上报、无广告 SDK
- **平台 Cookie 只存在本机**（`SharedPreferences`，文件名 `platform_accounts`），**未加密**，不上传
- 平台登录走**官方网页登录**（如 `passport.bilibili.com/login`），**不碰账号密码**
- 需要的权限：`INTERNET`、`FOREGROUND_SERVICE`、`POST_NOTIFICATIONS`、`RECEIVE_BOOT_COMPLETED`、`SYSTEM_ALERT_WINDOW`
- 所有网络请求只发往：B 站 / 抖音 / 快手 / 小红书 / 微博 的官方域名，`ttwid.bytedance.com`（抖音 ttwid 注册）

## 构建

源码不依赖 Gradle，用 Android SDK 的 `aapt2` + `d8` + `apksigner` 直接构建（脚本见本地构建脚本，未随此仓库提供）。

```bash
# 依赖：JDK 17、Android SDK 35、build-tools 35.0.0
# 目录：app/src/main/{java,res,AndroidManifest.xml}
```

## 许可证

本项目以 [Apache License 2.0](../LICENSE) 发布：可自由使用、修改、分发（含商业用途），详见仓库根目录的 `LICENSE` 文件。再发布时请保留本 README 中的 AI 声明与 YunX 致谢。

> 若你认为本项目的任何内容有问题，请开 Issue 联系。
