# 接入宿主 App

目标：在一个 Android/Compose App 中完成依赖、初始化、全局 UI 和发布侧准备，使更新链路可运行。
完整细节：[docs/INTEGRATION.md](https://github.com/IAmKings/ReleaseKite/blob/main/docs/INTEGRATION.md)。

## 1. 前置条件

- JDK 21；Android `minSdk >= 24`，`compileSdk/targetSdk` 与库一致（当前 36）；
- 宿主 App 已有自己的签名 release 构建；
- 公开 GitHub 仓库（`owner/repo`），且 Release 资产按契约命名；
- 如果使用 Compose UI：`releasekite-compose` 通过 `api` 暴露 Compose BOM 约束与
  `compose-ui`/`compose-ui-graphics`（BOM 是库的编译/传递下限，宿主可用自己的 BOM 对齐/覆盖）；
  `material3`/`activity-compose` 仍由宿主声明。

## 2. 选择模块

| 依赖 | 适用场景 |
|---|---|
| `releasekite-compose` | 推荐：需要现成更新弹窗、设置行/设置区；API 传递 `releasekite` + `releasekite-core` |
| `releasekite` | 只要 Android 适配（WorkManager/下载/安装/通知/存储），UI 自绘 |
| `releasekite-core` | 纯 JVM 引擎，自建平台适配/工具；不含 Android 实现 |
| `releasekite-source-gitea` | 可选 Gitea API v1 源（0.10.0，仅使用 Gitea 时加；不替换其它模块） |
| `releasekite-source-gitee` | 可选 Gitee API v5 源（0.12.0，仅使用 Gitee 时加；公开仓库匿名/私有可选 token） |

前三个不要同时重复声明；使用 `releasekite-compose` 时无需再手动加 `releasekite`/`releasekite-core`；Gitea/Gitee 源按需额外添加。

## 3. 添加仓库与依赖

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.github.IAmKings.ReleaseKite:releasekite-compose:v0.14.0")
    // 仅使用 Gitea/Gitee 源时额外添加
    // implementation("com.github.IAmKings.ReleaseKite:releasekite-source-gitea:v0.14.0")
    // implementation("com.github.IAmKings.ReleaseKite:releasekite-source-gitee:v0.14.0")

    // 宿主自己的 Compose 栈（版本按宿主工程；BOM 可用宿主自己的覆盖库传递的约束）
    implementation(platform("androidx.compose:compose-bom:<宿主 BOM 版本>"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    // activity-compose 也由宿主声明（示例 sample 使用 1.13.0）
}
```

Maven Central（0.13.0 起已发布；命名空间/GPG/Secrets 已配置，USER_MANAGED 演练通过并已丢弃；0.14.0 坐标 `io.github.iamkings:releasekite-compose:0.14.0`，发布验证状态见 ROADMAP）见 [INTEGRATION §1.3](https://github.com/IAmKings/ReleaseKite/blob/main/docs/INTEGRATION.md#13-maven-central013-起接入)。GitHub Packages 备选（需要 `read:packages` token；artifact 版本 `0.14.0`）见
[release-workflow.md](release-workflow.md) 的“GitHub Packages”一节；本地验证可先
`./gradlew publishToMavenLocal` 后加 `mavenLocal()`。

## 4. Application 初始化

初始化必须在任何 `ReleaseKite.manager` / `ReleaseKiteHost` 之前完成：

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        ReleaseKite.initialize(
            context = this,
            config = ReleaseKiteConfig(
                repository = "your-name/your-app",
                apkAssetPattern = Regex(""".*-release-signed\.apk$"""),
                metadataAssetSuffix = "-update.json",   // 灰度/强制必需；不用才置 null
                betaChannelEnabled = true,              // 是否允许用户开启 Beta（默认 true）
                // downloadMirrors 默认已内置大陆公共代理，无需填写；
                // 关闭传 emptyList()，自建镜像整体替换（https:// 且 / 结尾）
            ),
        )
        // 可选：ReleaseKite.schedulePeriodicCheck(this, intervalMinutes = 360) // 最小 15 分钟；默认仅非计量网络+电量不低
    }
}
```

- `repository` 必须匹配 `^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$`；
- `apkAssetPattern` 必须只命中一个 APK，否则 `IncompleteRelease`；
- `metadataAssetSuffix = null` 等于“始终 100%、非强制”；**不要照抄 sample 的 null 配置**；
- 其他节流/超时/缓存/镜像参数见 [API 契约](https://github.com/IAmKings/ReleaseKite/blob/main/docs/API_CONTRACT.md) §1.1。
- 0.5.0 起可选注入更新源：`ReleaseKite.initialize(context, config, updateSource = customSource)` 或
  `ReleaseKite.initialize(context, config, releasesApiBase = "https://...")`（默认仍为匿名
  `api.github.com`；`releasesApiBase` 必须 HTTPS）。默认 `GitHubUpdateSource` 会自动使用 ETag
  `If-None-Match`/304 复用缓存（304 仍会重新拉取 `-update.json`，保持 0.4.0 灰度/强制语义）；仅覆盖
  API base 时路径语义仍为 `<base>/latest` 与 `<base>?per_page=...`。
- 0.9.0 起支持自定义/私有下载源：
  - 公共/预签名 HTTPS 资产：在 `ReleaseKiteConfig` 传 `downloadHostAllowlist = setOf("files.example.com", ...)`
    后配合自定义 `UpdateSource` 调用 `ReleaseKite.initialize(context, config, updateSource = mySource)`，
    可复用内置 WorkManager/Worker/下载器；自定义源模式只允许白名单内的 HTTPS host（路径不限 GitHub
    release 布局，不使用内置 GitHub 镜像）；默认空集合保持 GitHub Release 行为。
  - 私有/鉴权源：在 `ReleaseKite.initialize(..., downloadScheduler = myScheduler)` 注入自定义
    `UpdateDownloadScheduler`/Worker，用 `HttpUpdateDownloader(allowedDownloadHosts = ..., requestHeadersProvider = ...)`
    下载；鉴权头仅每次尝试首跳发送、重定向剥离，token 不得写入 `DownloadRequest`/WorkManager Data/日志。
  - `releasesApiBase` 仍只改变版本检查 API base，不自动放宽下载 host 白名单。0.10.0 起 Gitea 提供可选纯 JVM 模块 `releasekite-source-gitea`：`GiteaUpdateSource(baseUrl, config, tokenProvider)` 负责 Gitea API v1 stable/beta（Stable 拒绝 draft/prerelease；Beta 忽略 draft 并取含 prerelease 的最高 SemVer）、Attachment `digest`/`.sha256` 与受信 host `-update.json`；公共资产仍需 `downloadHostAllowlist`，私有资产需自定义 `downloadScheduler`；token（`Authorization: token`）仅首跳、重定向剥离。
  - 完整示例与校验工具见 `samples/custom-source/README.md` 与 `scripts/validate-custom-source.py`；细节见
    [INTEGRATION §2.1](https://github.com/IAmKings/ReleaseKite/blob/main/docs/INTEGRATION.md#21-自定义更新源--私有-api-base050)。
  - 0.12.0 Gitee 可选源：`GiteeUpdateSource(baseUrl="https://gitee.com", config=config, tokenProvider=...)` 基于 Gitee API v5：Stable 遇到 latest prerelease 回退列表取最高非预览 SemVer，Beta 按 `direction=desc` 列表取含 prerelease 最高 SemVer；附件走 `attach_files`（无 digest，需同名 `.sha256` 或 `requireChecksum=false`），`-update.json` 从受信 host 拉取；公开仓库匿名，私有可选 `access_token` 仅作为 API/同 host metadata query（异常/空白按无 token、不落盘/日志）；内置下载需 `downloadHostAllowlist` 包含 `gitee.com` 与 `foruda.gitee.com`，CDN 不保证 Range。示例见 `samples/gitee-source/README.md` 与 [INTEGRATION §2.3](https://github.com/IAmKings/ReleaseKite/blob/main/docs/INTEGRATION.md#23-gitee-可选源0120)。

## 5. 挂载全局 UI（Compose）

```kotlin
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    AppContent()
                    ReleaseKiteHost() // 全局更新弹窗 + 生命周期 + 通知权限
                }
            }
        }
    }
}
```

`ReleaseKiteHost()` 负责：每进程一次的 `onAppEntered()`、回到前台的 `onAppResumed()`、前后台状态、
Android 13+ `POST_NOTIFICATIONS` 请求。0.11.0 可选后台周期检查在 `ReleaseKite.initialize` 后调用
`ReleaseKite.schedulePeriodicCheck(context, intervalMinutes = 360)`（最小 15 分钟，默认仅非计量网络+
电量不低；`unmeteredOnly=false` 允许移动网络）；`ReleaseKite.cancelPeriodicCheck(context)` 取消。
后台检查复用当前源与配置，发现新版本发「发现新版本」通知（ID 4204，点击只打开宿主），详见 [api-usage.md](api-usage.md) 与 canonical [INTEGRATION §5.5](https://github.com/IAmKings/ReleaseKite/blob/main/docs/INTEGRATION.md#55-后台周期检查0110)。
若不用 Compose 或不用 Host，必须自行补齐：

```kotlin
manager.onAppEntered()   // 冷启动每进程一次
manager.onAppResumed()   // 每次回到前台
ReleaseKite.onForeground() // Activity.onStart / 窗口进入前台
ReleaseKite.onBackground() // Activity.onStop / 窗口退出前台
```

如果不挂 `ReleaseKiteHost`，就自己用 `ReleaseKiteUpdateDialog(state, actions)` 渲染并调用 manager。

## 6. 设置页入口

```kotlin
val manager = ReleaseKite.manager

ReleaseKiteUpdateRow(manager = manager)          // 一行“检查更新”
ReleaseKiteSettingsSection(manager = manager)    // 自动检查 / Beta 通道 / 线路状态
```

`ReleaseKiteUpdateRow`/`ReleaseKiteSettingsSection` 在下载/校验/待安装权限期间会正确置灰；
自定义 UI 时必须保持同样的 phase/取消规则，参考 [api-usage.md](api-usage.md)。

## 7. 通知点击续装（可选但推荐）

后台下载完成后，通知会打开宿主 launcher 并携带 boolean extra
`io.github.releasekite.extra.INSTALL_UPDATE`。宿主 Activity 使用 `singleTop` 时可在
`onCreate`/`onNewIntent` 读取并主动续装：

```kotlin
if (intent?.getBooleanExtra("io.github.releasekite.extra.INSTALL_UPDATE", false) == true) {
    ReleaseKite.manager.installDownloadedIfReady()
}
```

不处理也不影响功能：`ReleaseKiteHost` 回到前台会自动校验并拉起安装器。

## 8. 权限、FileProvider、WorkManager、备份、R8

- **权限/组件**：库 manifest 自动合并 `INTERNET`、`ACCESS_NETWORK_STATE`、`POST_NOTIFICATIONS`、
  `FOREGROUND_SERVICE`/`FOREGROUND_SERVICE_DATA_SYNC`、`REQUEST_INSTALL_PACKAGES`、WorkManager 前台服务与 FileProvider；
  不申请存储权限。缺失权限不会崩溃：通知静默跳过、安装进入 `NeedInstallPermission`、网络状态按计量保守降级、
  FGS 启动失败降级无 FGS 下载；统一输出 `ReleaseKite` 警告日志（`adb logcat -s ReleaseKite`），详见 canonical INTEGRATION §5.6；
  WorkManager 依赖还会合并 `WAKE_LOCK`/`RECEIVE_BOOT_COMPLETED`，AndroidX 可能生成签名级 `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`；
  宿主合并后的完整权限表、缺失行为与日志示例见 canonical
  [README 权限清单与诊断](https://github.com/IAmKings/ReleaseKite/blob/main/README.md#权限清单与诊断) 与
  [INTEGRATION §5.6](https://github.com/IAmKings/ReleaseKite/blob/main/docs/INTEGRATION.md#56-权限清单与缺失诊断0111)；
- **FileProvider**：库使用独立子类 `io.github.releasekite.internal.ReleaseKiteFileProvider`，
  authority 为 `${applicationId}.releasekite.updates`；不要复用该 authority，也不要重复声明；
- **WorkManager**：不要禁用默认初始化；若宿主有自定义 `WorkerFactory`，确保
  `ReleaseKiteDownloadWorker(Context, WorkerParameters)` 与 0.11.0
  `ReleaseKitePeriodicCheckWorker(Context, WorkerParameters)` 可构造；周期检查唯一工作
  `releasekite-periodic-check`；
- **多进程**：只在主进程初始化/挂 Host；库未启用 WorkManager 多进程模式；
- **备份**：排除 `releasekite_update.xml` 与 `releasekite_download_target.xml`（示例见 INTEGRATION §6.3）；
- **R8**：库自带 consumer rules；宿主 release 开启 minify 后跑一次 Worker/FileProvider 验证。

## 9. 最小接入清单

- [ ] 已加 `releasekite-compose`（或按需 `releasekite`/`releasekite-core`）与宿主 Compose 栈；
- [ ] `ReleaseKite.initialize` 早于任何 manager/Host；
- [ ] 可选：`ReleaseKite.schedulePeriodicCheck(context, intervalMinutes)` 并确认通知权限（0.11.0，默认仅非计量网络+电量不低）；
- [ ] 根布局挂了 `ReleaseKiteHost()`（或自绘 UI 补齐生命周期）；
- [ ] 设置页使用 `ReleaseKiteUpdateRow`/`ReleaseKiteSettingsSection`（或按 API 自绘）；
- [ ] 宿主已配置与 `ReleaseKiteConfig` 一致的 Release 资产；
- [ ] `assembleDebug` 通过；
- [ ] release 构建验证未知来源、通知权限、FileProvider 与 WorkManager。

## 10. 常见接入错误

| 现象 | 原因/处理 |
|---|---|
| `IllegalStateException: ReleaseKite 尚未初始化` | 在 `initialize` 前调了 manager/Host；把初始化移到 Application |
| 首启就被强制锁死 | 照抄 sample 时 metadata 仍为 `null`？或真实 policy 的 `minSupportedVersion` 过高；生产用 `-update.json` 并检查 policy |
| `IncompleteRelease` | APK 资产 0 个或多个；收紧 `apkAssetPattern`，排除 unsigned/旁路 APK |
| 国内网络一直超时 | 默认已内置镜像；若被宿主覆盖成 `emptyList()` 或镜像全挂，检查 `downloadMirrors`（https + `/` 结尾）与线路冷却 |
| 通知不出现但下载完成 | 通知权限被拒是允许路径（`adb logcat -s ReleaseKite` 应见 `POST_NOTIFICATIONS` 警告）；Host 回到前台会自动续装；不要当成下载失败 |
| 安装器打不开 | 检查未知来源权限/`REQUEST_INSTALL_PACKAGES`（应见权限警告）；走 `NeedInstallPermission` 引导 |
| 网络/计量策略异常 | 查 `adb logcat -s ReleaseKite` 是否有 `ACCESS_NETWORK_STATE`/`INTERNET` 警告；缺失时库按安全降级运行 |
| Release 合并冲突 | 宿主自定义 FileProvider 时保留库的独立 provider 节点，不要 `tools:node="remove"` |
