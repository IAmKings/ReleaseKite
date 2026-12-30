# Gitea 可选源接入示例（0.10.0+）

`releasekite-source-gitea` 是独立纯 JVM 可选模块，只依赖 `releasekite-core`，不进入默认依赖图。
`GiteaUpdateSource` 实现 `UpdateSource`，负责 Gitea API v1 的版本发现、校验值解析与可选 `-update.json`。

## 1. 添加依赖

```kotlin
// app/build.gradle.kts（JitPack tag 版本；GitHub Packages/mavenLocal 用不带 v 的 0.12.1）
implementation("com.github.IAmKings.ReleaseKite:releasekite-source-gitea:v0.12.1")
```

## 2. 初始化（公共仓库/公共资产或预签名 URL）

```kotlin
val config = ReleaseKiteConfig(
    repository = "owner/repo", // Gitea 的 owner/repo（与 baseUrl 组合为 API 路径）
    apkAssetPattern = Regex(""".*-release-signed\.apk$"""),
    metadataAssetSuffix = "-update.json", // 不需要灰度/强制时置 null
    // 公共 Gitea 资产必须显式允许其 HTTPS host；有外部 CDN 也一并列出
    downloadHostAllowlist = setOf("gitea.example.com"),
)

ReleaseKite.initialize(
    context = this,
    config = config,
    updateSource = GiteaUpdateSource(
        baseUrl = "https://gitea.example.com", // 可带路径前缀，如 https://host/gitea
        config = config,
        tokenProvider = { null }, // 公共仓库无需 token
    ),
)
```

公共仓库的 Release 资产必须可由内置下载器直接访问（`browser_download_url` 为 HTTPS，host 在
`downloadHostAllowlist` 中；工具自动使用自定义源模式，不要求 GitHub release 路径）。Gitea API 的
stable/beta（Stable 拒绝 draft/prerelease；Beta 忽略 draft 并取含 prerelease 的最高 SemVer）、`digest`/`.sha256` 校验与 `-update.json` 合并由模块处理。

## 3. 私有仓库（需要 API token）

Gitea 模块的 `tokenProvider` 会以 `Authorization: token <token>` 访问 Gitea API 与受信 metadata host
（仅首跳发送，重定向剥离，不落盘/不写日志）。**资产下载**走内置下载器时不会自动带 token，因此：

- 若私有 Release 资产可生成公共/预签名 URL（或 token 由外部网关处理），仍可按上例配置
  `downloadHostAllowlist`；
- 若资产 URL 本身需要 `Authorization` 头，需要注入自定义 `downloadScheduler`（参考
  [`samples/custom-source/README.md`](../custom-source/README.md) 与
  `sample/.../CustomSourceAuthExample.kt`），自定义 Worker 的 `HttpUpdateDownloader.requestHeadersProvider`
  返回 `Authorization: token <token>`（或 `Bearer <token>`，按你的网关要求），并在下载时复用同一安全存储。

```kotlin
val config = ReleaseKiteConfig(
    repository = "owner/private-repo",
    metadataAssetSuffix = "-update.json",
    downloadHostAllowlist = setOf("gitea.example.com"),
)
ReleaseKite.initialize(
    context = this,
    config = config,
    updateSource = GiteaUpdateSource(
        baseUrl = "https://gitea.example.com",
        config = config,
        tokenProvider = { SecureTokenStore.giteaToken }, // 从安全存储/刷新逻辑读取
    ),
    // 私有资产需要鉴权头时：
    downloadScheduler = CustomSourceDownloadScheduler(this), // 使用相同 token 的 requestHeadersProvider
)
```

不要把 token 写进 `ReleaseKiteConfig`、Release 资产、URL query、WorkManager InputData 或日志。

## 4. 端点与行为要点

- Stable：`GET {baseUrl}/api/v1/repos/{owner}/{repo}/releases/latest`；若返回 draft/prerelease 按 `NoRelease` 失败安全处理；
- Beta：`GET {baseUrl}/api/v1/repos/{owner}/{repo}/releases?limit=N`（默认 N=10，可通过 `perPage` 调整，
  1..100；只取第一页），忽略 draft，按 SemVer 选最高版本（含 prerelease）；
- 资产：单 release 必须恰好命中一个匹配 `apkAssetPattern` 的 APK；`browser_download_url` 必须 HTTPS；
  校验值优先 Attachment `digest`（`sha256:<hex>`，较新 Gitea 提供），缺失时回退同名 `.sha256` 资产；
  默认 `requireChecksum=true`；
- 元数据：`-update.json` 只从 base host 或 `downloadHostAllowlist` 列出的受信 HTTPS host 拉取；
  仅在 base host 请求时带 token；拉取/解析失败回退 100%/非强制，不阻断更新；
- 错误：404 → `NoRelease`；403/429 → `Http(code, rateLimited=...)`；超时/IO → `Timeout`/`Network`；
  缺/多 APK → `IncompleteRelease`；缺校验值 → `NoChecksum`；坏 JSON/字段 → `Parse`（含 Beta 非 draft tag 全不可解析）。
- 模块不实现 ETag/304 缓存；如 Gitea 实例限流，可提高宿主刷新策略或自行包装 `UpdateSource`。

相关文档：[INTEGRATION §2.2](../../docs/INTEGRATION.md#22-gitea-可选源0100)、
[API_CONTRACT §4](../../docs/API_CONTRACT.md)、[ROADMAP](../../docs/ROADMAP.md)。
