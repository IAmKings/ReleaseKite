# 接入指南（5 分钟）

> ReleaseKite 目标是「一个 Application 初始化 + 一个根布局挂载」即可获得完整更新能力。
> 行为契约见 [`API_CONTRACT.md`](API_CONTRACT.md)，安全设计见 [`SECURITY.md`](SECURITY.md)。

## 0. 环境要求

| 项 | 要求 |
|---|---|
| minSdk | 24 |
| compileSdk / targetSdk | 36 |
| Kotlin | 2.4.x（Compose 编译器插件同版本） |
| JDK | 17+（仓库构建用 JDK 21） |
| Compose BOM | 与仓库 `gradle/libs.versions.toml` 对齐（示例 `2026.06.01`） |
| 宿主仓库 | 必须是 **public** GitHub 仓库（匿名 API 查询 + 公开资产下载） |

## 1. 添加依赖（约 1 分钟）

### 1.1 JitPack（推荐，坐标占位符）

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
    // JitPack 多模块坐标：com.github.IAmKings.ReleaseKite:<module>:<tag>
    // Compose UI + Android 适配层 + core（api 传递依赖，一步到位）
    implementation("com.github.IAmKings.ReleaseKite:releasekite-compose:v0.14.0")

    // 宿主自己的 Compose 栈（库仅 api 暴露 compose-ui/ui-graphics；
    // BOM/material3/activity-compose 等由宿主按自己的 Compose 版本声明）
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
}
```

> **坐标说明**：本仓库 JitPack 坐标为 `com.github.IAmKings.ReleaseKite:<module>:<tag>`
> （tag 如 `v0.14.0`）；根工程本身不发布制品，不要依赖
> `com.github.IAmKings:ReleaseKite`。
>
> 只需要部分模块时使用同样的坐标格式：
>
> ```kotlin
> // Android 适配层（无 Compose UI）
> implementation("com.github.IAmKings.ReleaseKite:releasekite:v0.14.0")
> // 纯 JVM 引擎（自建平台适配/工具）
> implementation("com.github.IAmKings.ReleaseKite:releasekite-core:v0.14.0")
> // Gitea 可选源（仅需要 Gitea 时加，0.10.0）
> implementation("com.github.IAmKings.ReleaseKite:releasekite-source-gitea:v0.14.0")
> // Gitee 可选源（仅需要 Gitee 时加，0.12.0）
> implementation("com.github.IAmKings.ReleaseKite:releasekite-source-gitee:v0.14.0")
> ```
>
> 本地验证/离线场景用 `./gradlew publishToMavenLocal` 发布后走 `mavenLocal()`，
> 坐标为本仓库默认 groupId：`com.github.IAmKings.ReleaseKite:releasekite-compose:0.14.0`（见 §1.2）。

### 1.2 本地 Maven 仓库 / GitHub Packages

本仓库的发布配置（`gradle/publishing.gradle.kts`）会把五个库模块（含可选 `releasekite-source-gitea` 与 `releasekite-source-gitee`）发布到 Maven Local：

```bash
./gradlew publishToMavenLocal
```

```kotlin
// settings.gradle.kts
repositories { mavenLocal() }

// app/build.gradle.kts
dependencies {
    // mavenLocal artifact 版本为 0.14.0（不带 v；JitPack tag 为 v0.14.0）
    implementation("com.github.IAmKings.ReleaseKite:releasekite-compose:0.14.0")
}
```

### GitHub Packages（需要 token）

仓库的 `publish-github-packages.yml` 会在 GitHub Release published 或手动 dispatch 时发布到
`https://maven.pkg.github.com/IAmKings/ReleaseKite`（使用 `GITHUB_TOKEN`，`packages: write`）。
消费端需要带 `read:packages` 的 token：

```kotlin
// settings.gradle.kts
repositories {
    maven {
        url = uri("https://maven.pkg.github.com/IAmKings/ReleaseKite")
        credentials {
            username = System.getenv("GITHUB_ACTOR")
            password = System.getenv("GITHUB_TOKEN") // read:packages
        }
    }
}

// app/build.gradle.kts（GitHub Packages artifact 版本 0.14.0）
implementation("com.github.IAmKings.ReleaseKite:releasekite-compose:0.14.0")
```

若依赖解析报 `401 Unauthorized`，先确认 token 带 `read:packages`（组织包还需检查包的可见性）；
GitHub Packages 不支持匿名访问。

### 1.3 Maven Central（0.13.0 起接入）

Maven Central 使用独立 groupId `io.github.iamkings`，五个模块与 JitPack/GitHub Packages 保持同一版本号；
JitPack/GitHub Packages 既有坐标不变。`io.github.iamkings` 命名空间、GPG 公钥与维护者 Secrets 已配置，
USER_MANAGED 验证演练已通过且 deployment 已丢弃，0.13.0 已正式发布；0.14.0 版本号/坐标已切换，发布验证后可直接使用 `io.github.iamkings` 坐标；
JitPack/GitHub Packages 渠道同样保留。

```kotlin
// 0.14.0 Maven Central 坐标（发布验证后可用）
implementation("io.github.iamkings:releasekite-compose:0.14.0")
// 可选模块同 group：io.github.iamkings:releasekite-source-gitea:0.14.0
```

发布流水线由 `.github/workflows/publish-maven-central.yml` 在 GitHub Release published 时自动执行
（也可手动 dispatch，确认参数与 `USER_MANAGED` 验证选项见 maintainer.md）；幂等性、bundle 校验与
发布后回读由 `scripts/publish-maven-central.sh` 负责。

## 2. Application 初始化（约 1 分钟）

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        ReleaseKite.initialize(
            context = this,
            config = ReleaseKiteConfig(
                // 你的公开 GitHub 仓库：owner/repo
                repository = "your-name/your-app",
                // 与该仓库 Release 资产命名保持一致（默认匹配任意 .apk，建议收紧）
                apkAssetPattern = Regex(""".*-release-signed\.apk$"""),
                // 元数据资产后缀（灰度/强制）；不使用可置 null
                metadataAssetSuffix = "-update.json",
                // 下载镜像：默认已内置大陆公共代理（直连失败才回退），通常无需配置；
                // 想只走直连传 emptyList()，想用自己的镜像则整体替换（https:// 且以 / 结尾）
                // 可选：单链接多分片并发下载（默认 1 关闭；4=固定分片；0=自适应：仅非计量网络大文件按大小/带宽选片）
                // downloadSegments = 0,
                // 可选：全局限速（bytes/s，默认 0 不限速；>0 时单流/分片/线路重试共享令牌桶，长期平均合计吞吐不超过该值，桶容量 1 秒允许首秒突发）
                // downloadMaxBytesPerSecond = 300_000,
            ),
        )
    }
}
```

要点：

- 必须在任何 `ReleaseKite.manager` / `ReleaseKiteHost` 使用之前初始化；
- `repository` 必须匹配 `^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$`，否则构造 `ReleaseKiteConfig` 抛异常；
- UA 默认由库生成（`ReleaseKite/<库版本> (<包名>)`），无需配置；
- `downloadMirrors` 默认已包含大陆可用的公共代理（`ghfast.top` / `gh-proxy.com` / `ghproxy.net`），
  直连失败才回退；传 `emptyList()` 关闭，注意镜像不覆盖 `api.github.com` 的版本检查。默认镜像仅在
  下载资产时可见来源 IP/时间与仓库资产路径（不发送检查数据、安装 ID 或凭据），完整性最终由
  整文件 SHA-256 + 安装前签名兜底，详见 [`SECURITY.md`](SECURITY.md)；
- `downloadSegments` 默认 1（单流）；设为 2..16 固定分片，设为 0 开启自适应分片（默认仅非计量网络，
  由 `adaptiveSegmentsUnmeteredOnly = true` 控制；按文件大小与下行带宽估计选 1..8 片），分段进度
  落盘支持断点续传（详见 [`API_CONTRACT.md`](API_CONTRACT.md) §1.1）；
- `downloadMaxBytesPerSecond` 默认 0（不限速）；>0 时对 APK 响应体启用令牌桶限速，单流、线路重试与
  所有并行分片共享同一上限（长期平均不超过上限，桶容量 1 秒配额允许首秒突发）；负数在构造配置时拒绝；
- `downloadNetworkPolicy` 默认 `DownloadNetworkPolicy.ANY`；设为 `UNMETERED_ONLY` 时仅 Wi‑Fi/以太网下载，
  计量网络在 Worker 预检阶段拦截并进入 `DownloadFailed(networkPolicyBlocked=true)`，UI 提示连接 Wi‑Fi 后重试；
- `downloadHostAllowlist` 默认空（GitHub 模式）；非空启用自定义源下载模式（仅允许列出的 HTTPS host，
  路径不限 GitHub release 布局，且不使用内置 GitHub 镜像）；详见 §2.1；
- 下载暂停/恢复通过 `ReleaseKite.manager.pauseDownload()` / `resumeDownload()` 或 Compose 弹窗的
  暂停/继续按钮触发；暂停保留 `.part`/分片进度并把暂停快照（公开 Release 元数据与本地进度）
  持久化到 `releasekite_update` 的 `paused_download`，跨进程恢复后不会自动续传，切通道、开始新下载、
  `dismiss()` 或失败会清理暂停快照；暂停态对应版本的 `.part`/分片即使超过 7 天也不会被缓存清理删除；
  旧自定义 Store 默认不持久化快照（进程内暂停/恢复仍可用）；
- 其余节流/超时/缓存参数都有默认值，见 [`API_CONTRACT.md`](API_CONTRACT.md) §1.1。

### 2.1 自定义更新源 / 私有 API base（0.5.0）

默认使用匿名 `https://api.github.com/repos/<repository>/releases`，并自动按通道保存 ETag：
第二次检查携带 `If-None-Match`，收到 `304` 时复用 Release 缓存信息（不消耗重复响应体）；但
`-update.json` 仍按 0.4.0 的语义重新拉取并应用，因此灰度/强制策略的独立调整会立即生效。
保持缓存命中只需要一次 API 请求，响应体为空；元数据请求数量与 0.4.0 相同。
国内镜像只回退 APK/元数据资产，不会代理 `api.github.com` 的版本检查。

**只替换 API base**（GitHub Enterprise / 自建兼容 API，必须 `https://`）：
> 注意：这只改变版本检查的 API 端点，不会自动放宽下载器的 host 白名单。GitHub Enterprise 的
> Release 资产若不在 `github.com` 上，请配置 `downloadHostAllowlist`（公共/预签名 URL）或注入
> 自定义 `downloadScheduler`（私有鉴权源）。

```kotlin
ReleaseKite.initialize(
    context = this,
    config = ReleaseKiteConfig(repository = "your-name/your-app"),
    // 该源要求 stable 路径为 <base>/latest，beta 路径为 <base>?per_page=...
    releasesApiBase = "https://github.example.com/api/v3/repos/your-name/your-app/releases",
)
```

**完全自定义 `UpdateSource`**（企业内网、Gitee、自建 JSON 等）：

```kotlin
val mySource = object : UpdateSource {
    override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> {
        // 返回 UpdateInfo（tag/version/apkUrl/sha256 等）或 UpdateException(...)
        return fetchFromMyServer(channel)
    }
}

// 0.9.0：公共/预签名 HTTPS 资产可直接走内置 WorkManager
ReleaseKite.initialize(
    context = this,
    config = ReleaseKiteConfig(
        repository = "your-name/your-app",
        // 非空 = 自定义源下载模式：仅允许这些 HTTPS host，路径不限 GitHub release 布局
        downloadHostAllowlist = setOf("files.example.com", "cdn.example.com"),
    ),
    updateSource = mySource,
)
```

- `updateSource` 与 `releasesApiBase` 都是可选参数，首次 `initialize` 生效；重复初始化保持幂等返回首次实例；
- `downloadHostAllowlist` 非空时进入自定义源下载模式：
  - 内置 `HttpUpdateDownloader` 只允许白名单内 HTTPS host（含重定向目标），不再要求 `github.com` 的
    `/<repository>/releases/download/` 路径；不会自动尝试 GitHub 镜像前缀；
  - 默认空集合 = GitHub Release 模式，原有 host/path 安全边界与默认镜像策略保持不变；
  - 支持公共 URL / 预签名 URL；不要把凭据写进 URL（会进入日志/历史记录）；
- **私有/需要鉴权头或特殊传输的自定义源**（GitHub private、企业内网带 token 等）：
  - 在 `ReleaseKite.initialize(..., downloadScheduler = myScheduler)` 注入自定义 `UpdateDownloadScheduler`
    （自定义 WorkManager Worker/调度器，实现 `DownloadRequest` → `DownloadWorkState` 契约），
    不需要再自行构造 `UpdateManager`；
  - Worker 内可用 `HttpUpdateDownloader(...)` 并传入
    `allowedDownloadHosts = setOf("files.example.com")` 与
    `requestHeadersProvider = { url -> if (url.host == "files.example.com") mapOf("Authorization" to "Bearer ${token()}") else emptyMap() }`，
    复用原有续传/分片/限速/SHA 校验；请求头只在每次尝试的首跳发送，重定向（含同 host）剥离；
  - token 只在宿主 Worker 的内存/安全存储读取，**不要**写入 `DownloadRequest`、WorkManager InputData、
    `ReleaseKiteConfig` 或日志；自定义 Worker 成功下载后应照内置 `ReleaseKiteDownloadWorker` 写入
    `SharedPrefsUpdateStore` 的 `downloadedVersion/downloadedApkPath`、更新进度通知，并返回
    `OUT_APK_PATH`（或由调度器映射为 `DownloadWorkState`）；
  - 自定义调度器必须读取并遵守 `DownloadRequest.networkPolicy`（`UNMETERED_ONLY` 时计量网络不应开始下载）；
- 版本发现请求（`UpdateSource`）的安全、鉴权与缓存策略由宿主负责；安装前默认 `AndroidApkValidator`
  仍校验包名/versionCode/签名证书连续性；
- 自定义 `UpdateStore` 如需跨进程 ETag，可实现新增的 `cachedEtag(channel)` /
  `saveCachedEtag(channel, etag)`；接口提供默认实现，旧自定义 Store 不改也能编译（仅不做条件请求）；
- 完整示例、鉴权源说明与校验工具见
  [`samples/custom-source/README.md`](https://github.com/IAmKings/ReleaseKite/blob/main/samples/custom-source/README.md) 与
  [`scripts/validate-custom-source.py`](https://github.com/IAmKings/ReleaseKite/blob/main/scripts/validate-custom-source.py)。


### 2.2 Gitea 可选源（0.10.0）

使用 Gitea（含自托管实例）作为版本源时，单独引入纯 JVM 可选模块：

```kotlin
// app/build.gradle.kts
implementation("com.github.IAmKings.ReleaseKite:releasekite-source-gitea:v0.14.0")
```

```kotlin
val config = ReleaseKiteConfig(
    repository = "owner/repo",
    // 公共/预签名资产走内置下载器时必须列出 Gitea/资产 HTTPS host
    downloadHostAllowlist = setOf("gitea.example.com"),
)

ReleaseKite.initialize(
    context = this,
    config = config,
    updateSource = GiteaUpdateSource(
        baseUrl = "https://gitea.example.com",
        config = config,
        // 公共仓库可省略；私有仓库从安全存储/刷新逻辑读取，不写进 config/日志
        tokenProvider = { secureStore.giteaToken },
    ),
)
```

- 查询端点：`GET {baseUrl}/api/v1/repos/{owner}/{repo}/releases/latest`（Stable）与
  `GET {baseUrl}/api/v1/repos/{owner}/{repo}/releases?limit=N`（Beta，忽略 draft，取含 prerelease 的
  最高 SemVer；非 draft 候选 tag 全部不可解析→`Parse`）；Gitea `latest` 若返回 draft/prerelease 按失败
  安全处理为 `NoRelease`；
- 鉴权使用 `Authorization: token <token>`，仅首跳发送、重定向剥离，不持久化/不写日志；API 重定向
  只允许同一 host；`tokenProvider` 抛出异常或返回空/空白均按无 token 处理（公共仓库可省略）；
- 资产 URL 必须 HTTPS；单 release 只允许一个匹配 APK；校验值优先 Attachment `digest`（`sha256:<hex>`），
  缺失时回退同前缀 `.sha256`，默认 `requireChecksum=true`；
- 可选 `-update.json` 会由 `GiteaUpdateSource` 从受信 host（base host 或 `downloadHostAllowlist`）拉取并
  合并 rollout/强制字段；仅在 base host 请求时附带 token；拉取/解析失败回退默认 100%/非强制；
- 私有仓库的**资产下载**仍需鉴权头：请按 §2.1 的私有源路径注入自定义 `downloadScheduler`（下载器
  `requestHeadersProvider` 返回 token）；Gitea 源自身的 token 只用于 API/metadata；
- Gitee 见 §2.3（0.12.0 可选源 `releasekite-source-gitee`）。

### 2.3 Gitee 可选源（0.12.0）

使用 Gitee API v5 作为版本源时，单独引入纯 JVM 可选模块：

```kotlin
implementation("com.github.IAmKings.ReleaseKite:releasekite-source-gitee:v0.14.0")

val config = ReleaseKiteConfig(
    repository = "owner/repo",                       // Gitee 仓库路径
    apkAssetPattern = Regex(""".*-release-signed\.apk$"""),
    metadataAssetSuffix = "-update.json",            // 需灰度/强制时保留
    // Gitee 附件初始 URL 在 gitee.com，会 302 到 foruda.gitee.com；内置下载器需同时允许两者
    downloadHostAllowlist = setOf("gitee.com", "foruda.gitee.com"),
    // requireChecksum = true（默认）：Gitee API 无 digest，必须上传同名 *.apk.sha256 附件
)

ReleaseKite.initialize(
    context = this,
    config = config,
    updateSource = GiteeUpdateSource(
        baseUrl = "https://gitee.com",               // 站点根；误传 /api/v5 末尾会自动归一化
        config = config,
        tokenProvider = { null },                    // 公开仓库可省略；私有仓库返回 Gitee access_token
        perPage = 20,                                // 发布列表每页数量 1..100（Beta/Stable 回退均按 desc 取最高 SemVer）
    ),
)
```

- 端点（内部 API base = `{baseUrl}/api/v5/repos/{owner}/{repo}`）：Stable 先 `GET .../releases/latest`；若返回
  prerelease/draft（实测 Gitee latest 可能返回 prerelease），再 `GET .../releases?page=1&per_page=N&direction=desc`
  并取最高 SemVer 的非 prerelease；Beta 直接走该列表取含 prerelease 最高 SemVer（过滤 draft；Selected
  `prerelease` 字段决定返回通道 BETA/STABLE）；
- 附件：`GET .../releases/{id}/attach_files?page=1&per_page=100`；仅取上传附件（不含源码 archive）；Gitee Swagger
  无 digest 字段，校验值回退附件名 `<apkName>.sha256`（`checksumAssetSuffix`）；缺失时默认 `NoChecksum`；
- `-update.json`：同 Gitea，从受信 host（base host、官方 `foruda.gitee.com` 或 `downloadHostAllowlist`）拉取，
  失败/坏 JSON 回退 100%/非强制；`metadataAssetSuffix = null` 关闭；
- 鉴权：公开仓库不需要 token；私有仓库可提供 `tokenProvider`，token 仅以 query
  `access_token=<urlencoded>` 发送到 API 及同 host metadata 请求，重定向不保留、不落盘、不写日志、不进入
  `UpdateInfo`；provider 抛异常/空白/未提供按无 token；私有资产下载仍需按 §2.1 注入自定义 `downloadScheduler`
  （或在允许的下载网关中处理 token）；
- 错误与限制：404→`NoRelease`；403/429→`Http(code, rateLimited=true)`（Gitee 实测限额返回 403 且无 X-RateLimit 头）；其他非 2xx→
  `Http(code)`；超时/IO→`Timeout`/`Network`；JSON/附件非法/全部 tag 不可解析→`Parse`；缺/多 APK→
  `IncompleteRelease`。Gitee 匿名 API 实测限流约 60 次/小时；列表仅第一页（`perPage` 最大 100），附件仅第一页
  最多 100 个；不实现 ETag/304；Gitee 附件 CDN 当前不保证 Range（实测返回 200 全量），下载器自动回退单流，
  多分片/断点续传不应依赖 Gitee CDN；
- 公开 Gitee API/附件匿名访问与匿名下载实测（`macrozheng/mall-admin-web` 等）、Range 限制与匿名限额记录见 [TESTING §4.3.2](TESTING.md)。
  模块级在线 E2E 因匿名 API 限额在本次验证时未完成；私有 token 真实验证需凭据，二者作为后续可选验证项；完整示例见 [samples/gitee-source/README.md](../samples/gitee-source/README.md)。

## 3. 挂载全局 UI（约 1 分钟）

```kotlin
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    AppContent()
                    // 全局更新弹窗 + 生命周期 + 通知权限
                    ReleaseKiteHost()
                }
            }
        }
    }
}
```

`ReleaseKiteHost` 负责：

- `onAppEntered()`（每进程一次：冷启动检查/展示缓存）；
- `onAppResumed()`（回到前台：通知被拒/权限返回后的续装）；
- 前后台通知（决定下载完成后自动安装还是发通知）；
- Android 13+ `POST_NOTIFICATIONS` 运行时权限请求（`requestNotificationPermission = true`，默认）。

如果宿主不是 Compose Activity，可以用 `ComposeView` 只承载 `ReleaseKiteHost()`；
也可以不挂 Host、完全自绘更新 UI，但此时**必须自己补齐 Host 负责的生命周期调用**，
否则冷启动自动检查 / 下载完成续装都不会发生：

```kotlin
// 冷启动（每进程一次）：检查更新/展示缓存/恢复待安装
manager.onAppEntered()
// 每次回到前台：通知被拒或安装权限返回后的自动续装
manager.onAppResumed()
// 前后台切换：决定下载完成时自动拉起安装器还是发通知。
// 每个 Activity/窗口在 onStart/onStop 成对调用；内部是引用计数，多 Activity 重叠不会误判。
ReleaseKite.onForeground() // Activity.onStart / 窗口进入前台
ReleaseKite.onBackground() // Activity.onStop / 窗口退出前台
// 渲染：无状态组件，状态与动作全部由宿主提供
ReleaseKiteUpdateDialog(state = state, actions = actions)
```

`manager.onAppEntered()` 内部有每进程一次的原子守卫，重复调用安全；`onAppResumed()`
应在每个 `Activity.onResume`（或 `Lifecycle.Event.ON_RESUME`）调用。

## 4. 设置页入口（约 1 分钟）

```kotlin
// 方式 A：自带完整设置区（自动检查开关 / Beta 开关 / 检查更新 / 线路状态）
ReleaseKiteSettingsSection(manager = ReleaseKite.manager)

// 方式 B：只要一行「检查更新」，点击 = 手动检查
ReleaseKiteUpdateRow(manager = ReleaseKite.manager)

// 方式 C：完全自定义 UI，只消费状态
val state by ReleaseKite.manager.state.collectAsState()
Text(state.phase.toString())
Button(onClick = { ReleaseKite.manager.checkNow() }) { Text("检查更新") }
```

也可以先用无状态的 `ReleaseKiteUpdateRow(state = ..., onClick = ...)` /
`ReleaseKiteSettingsSection(state = ..., onAutoCheckChange = ..., ...)` 自己接状态，
再用 `ReleaseKiteActions` 组合 `ReleaseKiteUpdateDialog`。

`ReleaseKiteHost` 在 0.8.0 起自动把暂停/继续按钮接到 `manager.pauseDownload()`/`resumeDownload()`；
自绘弹窗时在 `ReleaseKiteActions` 传入 `onPause = ReleaseKite.manager::pauseDownload`、
`onResume = ReleaseKite.manager::resumeDownload`（均有默认 no-op，旧调用无需改动）。暂停态不可通过
返回键/点外部关闭；设置页更新行显示暂停进度百分比与已下载/总大小。

## 5. 通知权限（Android 13+）

| 场景 | 行为 |
|---|---|
| Host 默认（`requestNotificationPermission = true`） | 首次需要下载时请求 `POST_NOTIFICATIONS`；`AndroidManifest` 中的权限由库清单合并 |
| 通知被允许 | 后台下载显示进度通知（0.13.0 起带「暂停」动作）；暂停后显示独立暂停通知（带「继续」动作）；完成后「更新已下载，点击安装」；0.11.0 后台周期检查发现新版本时显示「发现新版本」通知（点击打开应用，不触发安装） |
| 通知被拒绝/通知不可见 | 后台下载**继续**，只是没有通知；用户回到应用前台时 `onAppResumed` 自动校验并拉起安装器；周期检查仍缓存结果，下次前台展示 |
| 宿主自行管理权限 | `ReleaseKiteHost(requestNotificationPermission = false)`，在点击「立即更新」前自行请求，体验更可控 |

通知渠道：`releasekite_update`（由库创建）；进度 4201 / 完成 4202 / 更新可用 4204 / 暂停 4206 通知 ID 与
PendingIntent requestCode 4203/4205/4207/4208/4209 均为库内部约定，宿主不要复用这些 ID。

### 5.1 通知点击续装（可选但推荐）

后台下载完成后点击通知会打开**宿主 launcher**（库通过 `PackageManager.getLaunchIntentForPackage`
构造 PendingIntent，不硬编码宿主 Activity 类名），并携带 boolean extra：

```text
io.github.releasekite.extra.INSTALL_UPDATE = true
```

宿主可以在入口（Activity `onCreate`，或使用 `SingleTop` 时在 `onNewIntent`）读取该 extra 并
主动续装：

```kotlin
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleInstallUpdateExtra(intent)
        setContent { MaterialTheme { Box(Modifier.fillMaxSize()) { AppContent(); ReleaseKiteHost() } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleInstallUpdateExtra(intent)
    }

    private fun handleInstallUpdateExtra(intent: Intent?) {
        if (intent?.getBooleanExtra("io.github.releasekite.extra.INSTALL_UPDATE", false) == true) {
            // 跨进程可用：从持久化记录恢复待安装 APK 并拉起系统安装器。
            ReleaseKite.manager.installDownloadedIfReady()
        }
    }
}
```

**即使宿主完全不处理该 extra 也不影响功能**：`ReleaseKiteHost` 的 `onAppResumed()` 会在回到前台时
自动校验并拉起安装器（通知被拒/不可见时同样生效）；上面的入口处理只是让「点通知」的路径更直接。

### 5.2 安装结果细分与 PackageInstaller 路径（0.7.0）

默认 `installMode = UpdateInstallMode.LEGACY_INTENT` 保持旧行为（`ACTION_VIEW` 拉系统安装器）；
该路径无法从系统拿到取消/Play Protect 拦截等细分结果，回到应用时若 versionCode 未变化，
`UpdatePhase.InstallNotCompleted.reason` 为 `UNKNOWN`。

需要细分结果时显式选择 PackageInstaller 会话路径：

```kotlin
ReleaseKite.initialize(
    context = this,
    config = ReleaseKiteConfig(
        repository = "your-name/your-app",
        installMode = UpdateInstallMode.PACKAGE_INSTALLER,
    ),
)
```

- 通过 `PackageInstaller` 会话写入 APK 并提交，`InstallResultReceiver` 将状态映射为
  `InstallOutcomeKind`：`SUCCESS` / `CANCELLED`（`STATUS_FAILURE_ABORTED`）/
  `BLOCKED`（`STATUS_FAILURE_BLOCKED`，例如 Play Protect）/ `FAILED`（其它状态）；
  `STATUS_PENDING_USER_ACTION` 会拉起系统确认界面；
- 结果持久化在 `releasekite_update`，Manager 在回前台/冷启动时消费：非成功结果进入
  `UpdatePhase.InstallNotCompleted(info, reason, detail)`，Compose 弹窗/设置行按原因展示中英文文案；
  成功结果清理安装标记并发出 `UpdateEvent.InstallFinished(SUCCESS)`；
- 系统完成覆盖安装后 `PackageReplacedReceiver` 监听 `ACTION_MY_PACKAGE_REPLACED` 记录成功结果（仅存在 ReleaseKite 安装标记时；Play 商店等外部更新不会被误报）；接收器落盘在后台线程执行；
- 旧 `LEGACY_INTENT` 仍然可用，且旧宿主无需改配置；`InstallResultReceiver` /
  `PackageReplacedReceiver` 已由库清单声明（`exported=false`），宿主无需重复声明。

### 5.3 宿主可观测事件（0.7.0）

`UpdateManager.events` 是 best-effort `SharedFlow<UpdateEvent>`（不阻塞状态机，慢消费者可能丢事件）。
在宿主自己的协程范围收集即可：

```kotlin
lifecycleScope.launch {
    ReleaseKite.manager.events.collect { event ->
        when (event) {
            is UpdateEvent.CheckCompleted -> Unit   // event.info / event.failure
            is UpdateEvent.DownloadStarted -> Unit
            is UpdateEvent.DownloadCompleted -> Unit // event.apkPath
            is UpdateEvent.DownloadFailed -> Unit
            is UpdateEvent.InstallStarted -> Unit
            is UpdateEvent.InstallFinished -> Unit  // event.versionName / event.outcome.kind
        }
    }
}
```

事件只含本地状态，不上报服务器；安装结果细分依赖 `PACKAGE_INSTALLER` 或 `MY_PACKAGE_REPLACED`，
`LEGACY_INTENT` 未变化时 `InstallFinished` 的 outcome 为 `UNKNOWN`。

### 5.4 Play In-App Updates 与可移除 REQUEST_INSTALL_PACKAGES 的变体（0.7.0）

如果应用通过 Google Play 分发并希望使用 Play In-App Updates，推荐由宿主按
[Play Core 应用内更新官方指南](https://developer.android.com/guide/playcore/in-app-updates) 处理
Play 渠道的更新流程；ReleaseKite 继续负责 GitHub Release 渠道的检查/下载与自建分发。两条渠道的
版本发布节奏与 `versionCode` 必须保持一致，避免同一设备出现版本回退或重复提示。

不使用 ReleaseKite 内置系统安装器（例如全部安装由 Play 流程/企业 MDM 接管）时，宿主可注入自定义
`UpdateInstaller`（0.7.0 起 `ReleaseKite.initialize` 支持 `installer` 参数）：

```kotlin
val customInstaller = object : UpdateInstaller {
    override fun canInstallPackages(): Boolean = true

    override suspend fun install(apk: File): InstallResult {
        // 在这里接入 Play In-App Updates 或企业分发 SDK 的安装流程。
        // 若流程异步完成，宿主自行处理结果；返回 Launched 表示已接管安装入口。
        return InstallResult.Launched
    }

    override suspend fun install(apk: File, versionName: String): InstallResult = install(apk)

    override fun openInstallPermissionSettings() = Unit
}

ReleaseKite.initialize(
    context = this,
    config = ReleaseKiteConfig(repository = "your-name/your-app"),
    installer = customInstaller,
)
```

确认不再使用内置 `AndroidUpdateInstaller` 后，宿主可在自己的 `AndroidManifest.xml` 中移除权限
（需已声明 `xmlns:tools`）：

```xml
<uses-permission
    android:name="android.permission.REQUEST_INSTALL_PACKAGES"
    tools:node="remove" />
```

> ⚠️ 只有注入自定义安装器或明确不调用内置安装路径时才移除该权限；否则
> `installDownloadedIfReady()`/`onAppResumed()` 自动续装会因缺少权限失败或进入安装权限提示。
> 移除权限后 Play 渠道仍按 Play 政策与官方指南处理安装，ReleaseKite 的 `PackageInstaller`
> 路径不再可用。

### 5.5 后台周期检查（0.11.0）

宿主可在 `Application.onCreate` 中 `initialize` 之后按需启用后台周期检查（可选，默认关闭）：

```kotlin
ReleaseKite.initialize(context = this, config = ReleaseKiteConfig(repository = "your-name/your-app"))

// 可选：每 6 小时后台检查一次；默认仅 Wi‑Fi/以太网（非计量网络）且电量不低时执行
ReleaseKite.schedulePeriodicCheck(this, intervalMinutes = 360)
// 允许移动网络也检查：ReleaseKite.schedulePeriodicCheck(this, 360, unmeteredOnly = false)
// 运行时关闭：ReleaseKite.cancelPeriodicCheck(this)
```

- 调度使用 WorkManager 唯一周期任务 `releasekite-periodic-check`（tag 同名），最小间隔 `15` 分钟，
  重复调用会更新间隔与约束；`unmeteredOnly=true`（默认）要求 `NetworkType.UNMETERED`，
  `false` 允许 `CONNECTED`；同时要求 `requiresBatteryNotLow=true`。系统 Doze/厂商省电策略可能延后
  实际触发时间，不是精确定时服务；
- 必须在 `ReleaseKite.initialize` 之后调用（否则抛 `IllegalStateException`）；Worker 复用当前
  `UpdateSource`/config/store（含 Gitea/Gitee 可选源与自定义 `downloadScheduler`），无额外 token 输入/持久化；
- 后台检查不打断下载/安装流程：自动检查关闭、应用在前台、下载/校验/待安装/暂停快照存在或已有待安装
  记录时跳过；使用当前通道并遵守灰度/强制/dismissed（强制更新即使 dismissed 也提示）；仍在后台且非
  busy 时会同步可展示的 UI phase 与缓存（不发 `UpdateEvent`），因此点击通知回到同一进程也能立即展示结果；
- 发现可提示新版本 → 发「发现新版本」通知（通知 ID `4204`，点击打开宿主 launcher，**不携带**
  `INSTALL_UPDATE` extra，不会误触发安装）；无更新/灰度未命中/已取消/`NoRelease` 会取消旧提醒；
  检查失败只记录日志与尝试时间，不弹失败提示；
- 通知权限仍遵循 §5：Android 13+ 未授权时通知静默不可见，但检查结果已写入缓存，下次打开应用按正常
  流程展示；点击安装/下载流程不受周期检查影响；Manager 在 dismiss、关闭自动检查、切换通道、前台检查
  完成或开始下载时清理「发现新版本」通知（下载完成通知也会取消）；
- 自定义 `WorkerFactory` 需同时能构造 `ReleaseKiteDownloadWorker` 与 `ReleaseKitePeriodicCheckWorker`
  （库 consumer rules 已保留两者）；多进程宿主仍只在主进程初始化与调度。

### 5.6 权限清单与缺失诊断（0.11.1）

库 manifest 声明的权限（会合并到宿主）与缺失时的安全降级如下；**任何一项缺失都不应导致宿主崩溃**：

| 权限 | 类型 | 用途 | 缺失/拒绝时行为 |
|---|---|---|---|
| `INTERNET` | 普通权限 | API 检查、资产下载 | 检查/下载返回 `Network` 失败；`UpdateManager` 检查失败与 Worker 异常会写日志提示确认 `INTERNET` |
| `ACCESS_NETWORK_STATE` | 普通权限 | 网络预检、计量策略、带宽估计 | 按「可联网、计量网络」保守降级继续执行；输出 `ACCESS_NETWORK_STATE` 警告；`UNMETERED_ONLY` 会按计量策略拦截 |
| `POST_NOTIFICATIONS` | Android 13+ 运行时权限 | 更新可用/进度/完成通知 | 通知静默不显示，下载/校验/安装继续；输出 `POST_NOTIFICATIONS` 警告（每个 notifier 实例一次） |
| `REQUEST_INSTALL_PACKAGES` | 特殊应用权限 | 系统安装器 | 返回 `NeedInstallPermission`/`PermissionRequired`，不崩溃；输出 `REQUEST_INSTALL_PACKAGES` 警告；可调用 `openInstallPermissionSettings()` 引导；Play 变体注入自定义安装器后可移除 |
| `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC` | 普通权限/前台服务类型 | 后台下载前台服务 | 启动失败被捕获并降级为无 FGS 下载（下载/校验/待安装记录继续）；输出包含权限名的警告 |

- **不申请存储权限**；FileProvider 只暴露 `cacheDir/releasekite/updates/`。
- **依赖合并权限**：WorkManager 还会合并 `WAKE_LOCK`、`RECEIVE_BOOT_COMPLETED`，AndroidX 可能生成签名级
  `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`；以宿主最终 merged manifest 为准。
- **诊断日志**：所有权限/通知/安装/网络异常警告使用 Android log tag `ReleaseKite`，可用
  `adb logcat -s ReleaseKite` 过滤。典型消息包含 `POST_NOTIFICATIONS`、`REQUEST_INSTALL_PACKAGES`、
  `ACCESS_NETWORK_STATE`、`FOREGROUND_SERVICE`、`INTERNET` 或“系统通知已关闭/前台服务通知启动失败”。
- `ReleaseKite.initialize` 仍需在 `Application.onCreate` 调用；权限缺失只影响对应能力，不会让构造/检查/下载流程抛出未捕获异常。

### 5.7 通知栏暂停/继续（0.13.0）

0.13.0 起，下载中的进度通知（4201）带「暂停」按钮；暂停后由 `UpdateManager` 通过
`UpdateNotifier.notifyDownloadPaused()` 发送独立暂停通知（4206，非 ongoing、可点击打开宿主），带「继续」按钮。
点击按钮通过库内 `DownloadControlReceiver`（`exported=false`，显式 PendingIntent）调用现有
`pauseDownload()`/`resumeDownload()`：

- 接收器只接受 `PAUSE_DOWNLOAD`/`RESUME_DOWNLOAD` 两个 action，不携带配置、下载 URL 或 token；
- 进程被广播冷启动时依赖宿主既有的 `Application.onCreate → ReleaseKite.initialize()`；未初始化时安全忽略并写
  `ReleaseKite` 日志，不从 Intent 重建配置；
- 继续、取消、切换通道、开始新检查或 Init 丢弃失效暂停快照时，Manager 调用
  `cancelDownloadPaused()` 清除 4206；Worker 取消只清 4201，避免误删暂停通知；
- 暂停通知缺失/通知权限被拒时，应用内 Compose 暂停/恢复入口仍可用；不会影响下载状态机；
- 自定义 `UpdateNotifier` 可使用默认 no-op 回调保持兼容；需要自定义通知时实现两个新回调即可。

### 5.8 下载自动重试与冷启动暂停（0.14.0）

- 自动重试：仅对 `Network`、`Timeout`、HTTP 5xx/408/425/429 或 `rateLimited=true` 的 Http 失败自动重试；解析、校验、安装、下架等错误不重试。默认最多自动重试 2 次，基础退避 30 秒、单次上限 5 分钟；指数倍率 2、±20% 抖动、限流 4×。可通过 `ReleaseKiteConfig` 末尾的 `downloadAutoRetryMaxRetries`、`downloadAutoRetryBaseDelayMs`、`downloadAutoRetryMaxDelayMs` 调整，`maxRetries=0` 关闭跨任务自动重试。
- 重试等待期间不显示失败弹窗、不发送 `DownloadEvent.DownloadFailed`、不增强制失败计数；自动预算耗尽或遇到不可重试错误才进入最终 `DownloadFailed` 并只计一次。`UpdatePhase.Downloading` 末尾新增可选 `autoRetryNumber`/`nextRetryAtMillis`（默认 0），Compose 弹窗/设置行展示等待重试文案，进度条无障碍描述同步。
- 计划持久化：`UpdateStore.downloadRetryState()/saveDownloadRetryState()` 默认实现兼容旧自定义 Store；SharedPrefs 使用 `releasekite_update` 的 `download_retry` 单 key（schema=1）。重启后先通过 `UpdateDownloadScheduler.currentWorkState()`（WorkManager 查询唯一/绑定 WorkInfo；旧自定义调度器默认 null）对齐已有任务：WAITING 接管绑定、RUNNING 接管为当前下载、FAILED 仅在持久化 `workId` 与 WorkInfo id 匹配时按当前重试槽位结算（`workId` 在入队回调返回前同步 commit；未绑定/不匹配则重排当前槽位，不误耗预算）、无已有任务才按持久化序号和剩余延迟重排，不重置预算；先写状态再入队，取消/新下载/切通道/dismiss/手动 retry/成功/终态失败会清理。`UNMETERED_ONLY` 拦截不创建/续跑重试，暂停/恢复按既有暂停快照语义并清理重试状态。
- WorkManager：`UpdateDownloadScheduler.enqueueDelayed` 默认在当前进程延迟后调用 `enqueue`，`WorkManagerUpdateDownloadScheduler` 覆盖为 `setInitialDelay`、唯一工作 `REPLACE`、绑定目标与按 workId/唯一工作取消；旧自定义调度器无需改动即可编译。
- 冷启动立即暂停：Manager 在首个 `RUNNING` 前缓冲通知栏暂停动作，到达后按真实进度暂停、取消 Work、持久化 `PausedDownload` 并发出暂停通知；新下载/恢复/dismiss/切通道/终态清除缓冲，不影响 0.13.0 冷启动「继续」。

## 6. FileProvider / WorkManager / 备份 / R8

### 6.1 FileProvider

库的 `AndroidManifest.xml` 已自带 **独立的 provider 子类**（不是直接声明
`androidx.core.content.FileProvider`，避免与宿主已有 FileProvider 在 manifest merger 中冲突）：

```xml
<provider
    android:name="io.github.releasekite.internal.ReleaseKiteFileProvider"
    android:authorities="${applicationId}.releasekite.updates"
    android:exported="false"
    android:grantUriPermissions="true">
    <meta-data
        android:name="android.support.FILE_PROVIDER_PATHS"
        android:resource="@xml/releasekite_file_paths" />
</provider>
```

- 宿主**可以同时声明自己的 FileProvider**（例如自己的 `androidx.core.content.FileProvider`），
  库的 provider 使用独立类名，manifest 合并不会冲突；
- authority 固定为 `${applicationId}.releasekite.updates`：宿主**不要复用**该 authority，
  也无需自行声明该 provider；
- 只暴露 `cacheDir/releasekite/updates/`，不暴露宿主 filesDir/数据库等其它目录；
- 若宿主 manifest 用 `tools:replace` 覆盖 `<application>`，请保留合并后的 provider/service 节点。

### 6.2 WorkManager

- 依赖由 `:releasekite` 传入，宿主无需额外声明；
- 库使用 WorkManager 默认实例与唯一工作名 `releasekite-update-download`、tag `releasekite-update`；
  下载任务互斥，不会并发下载两个版本；0.11.0 可选周期检查使用唯一周期工作
  `releasekite-periodic-check`、tag 同名（见 §5.5）；
- 如果宿主自定义了 `Configuration.Provider` / `WorkerFactory`，必须保证默认
  `ReleaseKiteDownloadWorker(Context, WorkerParameters)` 与
  `ReleaseKitePeriodicCheckWorker(Context, WorkerParameters)` 构造器可被实例化（consumer rules 已保留）；
- 不要禁用 WorkManager 的默认初始化（`androidx.work.WorkManagerInitializer`）；
- **多进程宿主**：`ReleaseKite.initialize` 会创建进程内单例、WorkManager 调度器与 SharedPreferences
  状态；库未启用 WorkManager 多进程模式，请只在**主进程**初始化/挂 Host，避免子进程重复处理
  下载状态或重复拉起安装器。若必须多进程，需要宿主自行保证只有主进程调用 `initialize`。

### 6.3 备份排除

更新状态写在两个 SharedPreferences 文件中：
- `releasekite_update`：检查节流/缓存/线路健康/待安装记录；
- `releasekite_download_target`：本次下载的完整 `UpdateInfo` 与 `workId` 绑定（跨进程恢复下载身份用）。
`cacheDir` 默认不参与 Auto Backup，但 SharedPreferences 会被备份/迁移。示例应用
（`sample`）直接 `android:allowBackup="false"`；若你的应用需要备份，请排除这两个文件：

```xml
<!-- res/xml/backup_rules.xml（Android 12+ 用 dataExtractionRules，12 以下用 fullBackupContent） -->
<data-extraction-rules>
    <cloud-backup>
        <exclude domain="sharedpref" path="releasekite_update.xml" />
        <exclude domain="sharedpref" path="releasekite_download_target.xml" />
    </cloud-backup>
    <device-transfer>
        <exclude domain="sharedpref" path="releasekite_update.xml" />
        <exclude domain="sharedpref" path="releasekite_download_target.xml" />
    </device-transfer>
</data-extraction-rules>
```

```xml
<manifest ...>
    <application
        android:dataExtractionRules="@xml/backup_rules"
        android:fullBackupContent="@xml/backup_rules_legacy">
</manifest>
```

> 排除只是最佳实践：更新状态丢失只会导致重新检查一次，不会影响已安装应用。

### 6.4 ProGuard / R8

- `:releasekite` 已提供 `consumer-rules.pro`，自动保留 WorkManager Worker 构造器；
- 其它实现均为普通 Kotlin 代码 + `org.json`/`kotlinx.serialization` DOM，无需额外 keep；
- 若宿主使用 full-mode R8 且遇到 `Missing class` 警告，先确认 WorkManager 是 `runtimeOnly` 还是
  被 `tools:node="remove"` 移除；`sample` 的 release 变体已开启 `isMinifyEnabled=true` +
  `isShrinkResources=true`，是 consumer rules/Worker 在混淆下的持续回归门禁。

## 7. 发布侧准备（约 1 分钟）

宿主仓库需要提供与配置匹配的 Release 资产（详见 [`RELEASE_PIPELINE.md`](RELEASE_PIPELINE.md)）：

```text
your-app-<version>-<sha7>-release-signed.apk
your-app-<version>-<sha7>-release-signed.apk.sha256
your-app-<version>-<sha7>-update.json        # 可选：灰度/强制；metadataAssetSuffix = "-update.json"
```

- tag 形如 `v1.2.3`，且与 `versionName` 一致；
- 预发布用 `v1.2.3-beta.1`（tag 含 `-`），GitHub Release 必须标记 prerelease；
- 资产选择规则：`apkAssetPattern` 匹配**恰好一个**资产，否则报 `IncompleteRelease`；
- APK 的 `versionCode` 必须严格大于已安装版本，签名证书必须与已安装应用一致。

## 8. 常见问题（FAQ）

| 现象 | 原因 / 处理 |
|---|---|
| `ReleaseKite.manager` 抛未初始化异常 | `initialize` 未调用或晚于 UI；放到 `Application.onCreate` 第一行区域，并可在使用前 `ReleaseKite.isInitialized()` 判断 |
| 检查结果 `NoRelease` | 仓库不是 public、`repository` 写成 URL、或只有 draft/prerelease（stable 通道不会返回 prerelease） |
| 检查结果 `IncompleteRelease` | 资产名不匹配 `apkAssetPattern`，或同一 Release 匹配到 0/多个 APK；检查发布产物命名 |
| `NoChecksum` | 未上传 `.sha256` 且 Release API 没有 digest；建议保留 `requireChecksum = true`（默认） |
| 下载总是 `Network`/`Timeout` | 默认已内置大陆镜像；若被覆盖成 `emptyList()` 或镜像全挂，显式配置 `downloadMirrors`（`https://` 且以 `/` 结尾）；镜像仅看到公开 APK，完整性由 SHA-256 + 签名兜底 |
| 下载完成但安装提示「安装包无效或签名不一致」 | 包名、`versionCode`（必须更大）或签名证书与已安装应用不一致——自更新必须同签名、版本号递增 |
| 通知不出现 | Android 13+ `POST_NOTIFICATIONS` 被拒；下载仍继续，回前台会自动续装（也可让 Host 请求权限） |
| 弹「需要安装权限」 | 首次安装未知应用需授权；点「去设置」授权后返回即可自动继续安装 |
| 冷启动/隔几小时不自动检查 | 冷启动设计节流：成功后 24h、失败后 1h 退避；需要后台周期检查时显式调用 `ReleaseKite.schedulePeriodicCheck(context, intervalMinutes)`（0.11.0，最小 15 分钟，默认仅非计量网络+电量不低）；手动「立即检查」始终绕过 |
| 周期检查没有准时触发/没通知 | 检查 WorkManager 约束（默认仅非计量网络、电量不低）、系统 Doze/省电策略与通知权限；只有可提示新版本且未被 dismissed/灰度拦截时才发通知，强制更新优先 |
| 打开 Beta 仍看不到预发布 | 通道开关未开（`setChannel(BETA)` / 设置区开关）、tag 未含 `-`、或 Release 未标记 prerelease |
| 新版本存在但只显示「分批推送」 | 灰度未命中本机分桶（`rolloutPercent < 100`）；0% 与 100% 是可验证边界 |
| 下载长时间 0% | 旧版本 WorkManager 约束问题；新版本有 20s 启动看门狗 + 网络预检，会转为可重试失败 |
| 上架 Google Play 被拒 | `REQUEST_INSTALL_PACKAGES` 自更新政策限制；Play 分发应改用 Play In-App Updates，见 [`SECURITY.md`](SECURITY.md) |

## 9. 最小接入清单

- [ ] `settings.gradle.kts` 添加 JitPack/本地仓库；
- [ ] `app/build.gradle.kts` 依赖 `releasekite-compose`；
- [ ] `Application.onCreate` 调用 `ReleaseKite.initialize(...)`；
- [ ] 可选：`ReleaseKite.schedulePeriodicCheck(context, intervalMinutes)` 并确认通知权限（0.11.0）；
- [ ] 根布局挂 `ReleaseKiteHost()`；
- [ ] 设置页放 `ReleaseKiteSettingsSection(manager = ReleaseKite.manager)` 或
      `ReleaseKiteUpdateRow(manager = ReleaseKite.manager)`；
- [ ] Release 流水线产出 APK + `.sha256` + （可选）`-update.json`，tag = `v<versionName>`；
- [ ] 真机走查普通更新 / Beta / 灰度 0%、100% / 强制 / 镜像（清单见 [`TESTING.md`](TESTING.md)）。
