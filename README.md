# 小布のMC版本库 · Android

小布のMC版本库的 Android 客户端，提供 Minecraft 基岩版客户端与 BDS 服务端版本浏览、下载管理，以及应用内实用工具入口。

- 网站：https://mcdl.xbu.hk
- 工具站：https://mctool.xbu.hk
- 仓库：https://github.com/SSS6r6r6SSS/McdlAndroid
- 当前源码版本：**1.7**（`versionCode = 11`）
- 应用包名：`hk.xbu.mcdl`
- 系统要求：**Android 8.0 / API 26 及以上**

## 功能

- 浏览和搜索 BE 正式版、测试版，以及 BDS 正式版、测试版。
- 按平台、架构及包体类型选择下载，下载前在应用内完成人机验证。
- 应用内下载中心，支持进度查看、暂停、继续、取消和失败重试。
- 下载设置，包括并发线程、重试参数和自定义保存位置。
- 读取网站公开公告、关于信息、联系方式与评论，支持验证后发表评论、回复。
- 检查 App 新版本。
- 在设置中选择主站公布的可信节点，切换前检查可用性；已有下载保留创建时的节点信息。
- 客户端、服务端列表顶部提供对应的实用工具入口，网页在应用内打开。
- 工具页支持文件选择及导出保存，适用于 `level.dat`、`server.properties` 等编辑操作。
- 关于页面底部展示 App 备案号：**粤ICP备2026092731号-2A**。

> 工具页面需要联网及可用的 Android System WebView。文件选择和保存使用系统文档界面；当前工具文件导出上限为 16 MiB。非 HTTPS 协议的外部应用跳转会被阻止。

## 技术栈

Kotlin、Jetpack Compose、Material 3、Android WebView、OkHttp、Kotlin Coroutines、Coil、Markwon、JUnit。

## 开发环境

- 支持当前 Android Gradle Plugin 的 Android Studio。
- **JDK 17**（项目使用 Java 17 工具链）。
- Android SDK Platform 35 及相应构建工具。
- Gradle 8.9，优先使用仓库自带的 Gradle Wrapper。

首次构建需要联网下载 Gradle 和依赖；仅在依赖缓存齐全时使用 `--offline`。

## 获取源码

```bash
git clone https://github.com/SSS6r6r6SSS/McdlAndroid.git
cd McdlAndroid
```

使用 Android Studio 打开仓库根目录，配置 Android SDK 后同步 Gradle。若通过命令行构建，可在本机 `local.properties` 中设置 `sdk.dir`，或设置 `ANDROID_HOME`。本机配置不要提交到仓库。

## 构建与测试

### Windows

```bat
gradlew.bat assembleDebug
gradlew.bat testDebugUnitTest lintDebug
```

### macOS / Linux

```bash
chmod +x gradlew
./gradlew assembleDebug
./gradlew testDebugUnitTest lintDebug
```

调试安装包输出位置：

```text
app/build/outputs/apk/debug/app-debug.apk
```

没有私有签名配置时，Debug 使用开发机的调试签名。自行构建的调试包通常无法直接覆盖生产签名的安装包；请使用测试设备或独立测试环境，避免卸载操作造成应用数据丢失。

## 正式版签名

**公开源码不包含生产签名密钥、签名密码或私有配置。**

Release 构建必须提供自己的签名配置，否则会主动报错。默认读取仓库外部的：

```text
../android-signing/signing.properties
```

也可以设置环境变量 `MCDL_SIGNING_PROPERTIES`，指向自己的配置文件。配置格式如下，示例仅为占位符：

```properties
storeFile=release.jks
storePassword=YOUR_STORE_PASSWORD
keyAlias=YOUR_KEY_ALIAS
keyPassword=YOUR_KEY_PASSWORD
```

`storeFile` 相对于 `signing.properties` 所在目录解析。密钥和配置文件应保存在仓库之外。提供配置后，当前构建脚本也会将该签名用于 Debug，请留意测试包的签名来源。

```bash
# macOS / Linux
export MCDL_SIGNING_PROPERTIES="/your/private/path/signing.properties"
./gradlew testReleaseUnitTest lintRelease assembleRelease
```

```powershell
# Windows PowerShell
$env:MCDL_SIGNING_PROPERTIES = "C:/your/private/path/signing.properties"
.\gradlew.bat testReleaseUnitTest lintRelease assembleRelease
```

正式安装包输出位置：

```text
app/build/outputs/apk/release/app-release.apk
```

只有使用与已安装应用相同的签名证书，才能保持正常的覆盖升级关系。请勿提交生产密钥、密码或其他凭据。

## 目录结构

```text
app/
  src/main/
    java/hk/xbu/mcdl/    # 原生页面、网络、验证、下载与工具页
    res/                # 图标、主题和文件访问配置
    AndroidManifest.xml
  src/test/             # 下载协议、文件传输和节点测试
gradle/wrapper/         # Gradle Wrapper
build.gradle.kts
settings.gradle.kts
gradle.properties
gradlew
gradlew.bat
```

主要模块：

| 文件 | 作用 |
| --- | --- |
| `MainActivity.kt` | 导航、首页、版本列表与关于页面 |
| `SiteNodes.kt` | 可信节点解析与选择 |
| `Verification.kt` | 公开接口及人机验证流程 |
| `DownloadService.kt` / `FileTransfer.kt` | 后台下载与文件传输 |
| `DownloadStore.kt` / `DownloadSettings.kt` | 下载状态和设置 |
| `ToolBrowser.kt` | 应用内工具网页、导航及文件导入导出 |

## 网络与数据

本仓库是 Android 客户端，不包含网站后端或版本库数据库。版本、公告等内容由网站公开接口提供；工具网页由工具站提供，实际可用性取决于服务端和网络状态。

人机验证由服务端核验，客户端不应内置验证私钥或通过修改源码绕过授权。现有下载使用创建任务时保存的地址与请求头信息，不因后续切换节点而自动改写。

公开源码已排除生产签名材料、私有配置、本机 SDK 路径、构建缓存、日志及 APK。公开站点地址和运行时请求字段不属于服务端机密凭据。

## 验证状态

1.7 发布构建已通过 `testReleaseUnitTest`、`lintRelease` 和 `assembleRelease`，现有 26 项单元测试通过。这些测试不等于工具网页的真机端到端验证；内嵌网页交互、文件选择与导出、不同 WebView 版本及真实网络下载仍需在设备上验收。

## 反馈

提交 Issue 时，请提供 App 版本、Android 版本、复现步骤及脱敏后的错误信息。不要上传访问令牌、签名材料、密码、个人文件或完整私密配置。

## 声明与许可

本项目不是 Minecraft 官方产品，与 Mojang Studios 或 Microsoft 无从属关系。Minecraft 及相关商标、资源的权利归各自权利人所有；第三方依赖遵循各自许可证。

本 README 不构成开源许可证授权。请以仓库中的实际许可证文件为准；若尚未提供许可证，使用、修改及再分发前请联系仓库维护者确认授权范围。
