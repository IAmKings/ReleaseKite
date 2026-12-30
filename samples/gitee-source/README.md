# Gitee 可选源接入示例（0.12.0+）

`releasekite-source-gitee` 是独立纯 JVM 可选模块，只依赖 `releasekite-core`，不进入默认依赖图。
`GiteeUpdateSource` 基于 Gitee API v5，负责公开/私有 Gitee Release 的版本发现、附件解析与可选 `-update.json`。

## 1. 添加依赖

```kotlin
// app/build.gradle.kts（JitPack tag 版本；GitHub Packages/mavenLocal 用不带 v 的 0.12.0）
implementation("com.github.IAmKings.ReleaseKite:releasekite-source-gitee:v0.12.0")
```

## 2. 初始化（公开仓库，无需 token）

```kotlin
val config = ReleaseKiteConfig(
    repository = "owner/repo", // Gitee 的 owner/repo
    apkAssetPattern = Regex(""".*-release-signed\.apk$"""), // 必须恰好命中一个附件
    metadataAssetSuffix = "-update.json", // 不需要灰度/强制时置 null
    // Gitee 附件初始地址为 gitee.com，通常 302 到 foruda.gitee.com 签名地址；内置下载器需两 host 都在白名单
    downloadHostAllowlist = setOf("gitee.com", "foruda.gitee.com"),
    // Gitee API v5 无 digest 字段；requireChecksum=true 时需上传同名 .apk.sha256 附件
    // Gitee 附件 CDN 不保证 Range，建议 downloadSegments = 1（默认）
)

ReleaseKite.initialize(
    context = this,
    config = config,
    updateSource = GiteeUpdateSource(
        baseUrl = "https://gitee.com", // 站点根；误传 /api/v5 末尾会自动归一化
        config = config,
        tokenProvider = { null }, // 公开仓库可省略
        perPage = 20, // releases 列表每页数量 1..100（仅取第一页）
    ),
)
```

公开仓库的 Release API 与附件可匿名访问，不需要 token；Gitee 匿名 API 实测限流约 60 次/小时
（403/429 映射为 `Http(rateLimited=...)`）。Gitee 的 `releases/latest` 可能返回 prerelease，
`GiteeUpdateSource` 会在 Stable 下回退列表选择最高非预览 SemVer。

## 3. 私有仓库（可选 token）

```kotlin
ReleaseKite.initialize(
    context = this,
    config = config,
    updateSource = GiteeUpdateSource(
        baseUrl = "https://gitee.com",
        config = config,
        tokenProvider = { SecureTokenStore.giteeAccessToken },
    ),
    // 私有附件下载通常需要在下载端附加 token/签名 URL，按 0.9.0 自定义私有源模式注入 downloadScheduler
    // downloadScheduler = CustomSourceDownloadScheduler(this),
)
```

- Gitee API v5 的鉴权参数是 query `access_token`，模块只把 token 附加到 API 与同 host metadata 请求；
  provider 抛异常、返回空白或未提供均按无 token；token 不落盘/不写日志/不进入 `UpdateInfo`，重定向不保留；
- 私有仓库的真实 token 验证需要宿主自己的 Gitee 账号/仓库凭据，作为可选验证项记录在 ROADMAP；
  私有资产下载不由此模块完成，需自定义 `downloadScheduler` 或鉴权网关。

## 4. 行为与端点要点

- Stable：`GET {baseUrl}/api/v5/repos/{owner}/{repo}/releases/latest`；若返回 `prerelease`/`draft`，回退
  `GET .../releases?page=1&per_page=N&direction=desc` 取最高非预览 SemVer；
- Beta：`GET .../releases?page=1&per_page=N&direction=desc`，过滤 draft 后取含 prerelease 的最高 SemVer
  （返回通道按选中 Release 的 `prerelease` 标为 BETA/STABLE）；
- 附件：`GET .../releases/{id}/attach_files?page=1&per_page=100`（仅第一页最多 100 个）；只从附件选 APK/校验/
  元数据，源码 archive 不参与；
- 校验：附件无 digest（若未来响应提供 `sha256:<hex>` 会优先），回退同名 `.apk.sha256` 附件；`requireChecksum=true`
  且均无 → `NoChecksum`；
- 元数据：`-update.json` 只从受信 host（base host、官方 `foruda.gitee.com` 或 `downloadHostAllowlist`）拉取；
  失败/坏 JSON 回退 100%/非强制，不阻断更新；
- 错误：404 → `NoRelease`；403/429 → `Http(code, rateLimited=true)`；超时/IO → `Timeout`/`Network`；坏 JSON/字段非法/
  全部 tag 不可解析 → `Parse`；缺/多 APK → `IncompleteRelease`；缺校验值 → `NoChecksum`；
- 传输：API/metadata 复用 core `SafeHttpClient`；不实现 ETag/304；Gitee 附件 CDN 对 Range 请求实测返回 200 全量，
  下载器自动回退单流，多分片/断点续传不应依赖 Gitee CDN。

相关文档：[INTEGRATION §2.3](../../docs/INTEGRATION.md#23-gitee-可选源0120)、
[API_CONTRACT §5](../../docs/API_CONTRACT.md)、[ROADMAP](../../docs/ROADMAP.md)、[TESTING](../../docs/TESTING.md)。
