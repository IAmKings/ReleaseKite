# 自定义/私有更新源接入示例（0.9.0+）

本目录给 `ReleaseKite.initialize(..., updateSource = ...)` 的接入者提供可复制起点。默认公开
GitHub Release 用户不需要这里的任何配置，原“零服务端”用法完全不变。

## 文件

- `release.example.json`：自定义源 manifest 示例（字段对应 `UpdateInfo`）。
- `JsonUpdateSource.kt`：读取 HTTPS JSON manifest 的参考 `UpdateSource` 实现（复制到宿主适配）。
- `../../scripts/validate-custom-source.py`：在发布前校验 manifest、可选 APK 哈希与 `-update.json`。

## 路径 A：公共 / 预签名 HTTPS 资产（内置 Worker，最简）

1. 把 APK、`.sha256`、可选 `-update.json`/manifest 放到你自己的 HTTPS 主机（CDN、对象存储预签名 URL、
   Gitee/Gitea 公共附件或其他对象托管）。
2. 在宿主实现 `UpdateSource`（`JsonUpdateSource.kt` 是示例），返回 `UpdateInfo`。
3. 初始化时显式配置下载 host 白名单：

```kotlin
ReleaseKite.initialize(
    context = this,
    config = ReleaseKiteConfig(
        repository = "your-name/your-app", // 仍需合法 owner/repo 形状；作为本地存储/任务标识
        metadataAssetSuffix = null,       // 示例：若 manifest 已内含强制/灰度策略可关闭资产元数据
        downloadHostAllowlist = setOf("files.example.com", "cdn.example.com"),
        // 可选：仅 Wi‑Fi/非计量网络下载
        // downloadNetworkPolicy = DownloadNetworkPolicy.UNMETERED_ONLY,
    ),
    updateSource = JsonUpdateSource(
        manifestUrl = "https://files.example.com/releases/latest.json",
    ),
)
```

要点：

- `downloadHostAllowlist` 非空进入**自定义源下载模式**：只允许列出的 HTTPS host（含重定向目标），
  不再要求 GitHub `/<repository>/releases/download/` 路径，也不会自动尝试内置 GitHub 镜像；
- 白名单为空时仍是 GitHub Release 安全边界；**不要**把第三方 host 写成通配符或加入不可信域名；
- 签名/包名/versionCode/APK 证书连续性仍由默认 `AndroidApkValidator` 校验；
- APK 下载 URL 或 manifest 中的 `sha256`/`sha256Url` 必须为 HTTPS；不要把凭据放进 URL；
- 自定义源路径不经过 `GitHubUpdateSource` 的资产元数据拉取：`metadataAssetSuffix` 在自定义源模式下不会被消费。
  `rolloutPercent`/`minSupportedVersion` 应直接放在 `UpdateSource` 返回的 `UpdateInfo`（如示例 manifest 字段）中，
  或由你的 `UpdateSource` 自行获取/合并；`metaUrl` 不会被库自动拉取。`--update-json` 仅用于校验你另行托管的
  `-update.json` 文件，库不会自动读取它。

### 发布前校验

```bash
python3 scripts/validate-custom-source.py \
  samples/custom-source/release.example.json \
  --allow-host files.example.com \
  --apk /path/to/example-app-1.2.3.apk \
  --update-json /path/to/example-app-1.2.3-update.json
```

校验器检查 JSON 字段/类型/版本格式、URL 是否为 HTTPS、host 是否在白名单内、SHA-256 格式、APK
大小与 SHA-256 是否匹配，以及（可选）另行托管的 `-update.json` 的 schema/rolloutPercent/minSupportedVersion
规则；`--update-json` 仅做文件校验，自定义源需要在 `UpdateSource` 中自行拉取/合并该文件。
不传 `--apk`/`--update-json` 时仅做 manifest 静态校验。

## 路径 B：私有 / 需要鉴权头的源（注入自定义 downloadScheduler）

路径 A 支持公共/预签名 URL。若 APK 需要 `Authorization` 等请求头（私有 Gitea、企业内网 OAuth 等）：

1. 实现 `UpdateSource` 获取版本信息（可在自己的 HTTP 客户端中带 token）。
2. 在 `ReleaseKite.initialize` 末尾传入 `downloadScheduler = myScheduler`；调度器/Worker 负责把
   `DownloadRequest` 转为 `DownloadWorkState` 并驱动下载（实现方式参考仓库内置
   `WorkManagerUpdateDownloadScheduler`/`ReleaseKiteDownloadWorker`）。
3. Worker 内复用 `HttpUpdateDownloader`，显式配置 host 白名单和请求头提供器：

```kotlin
val downloader = HttpUpdateDownloader(
    config = ReleaseKiteConfig(
        repository = request.repository,
        downloadMirrors = emptyList(),
        requireChecksum = request.requireChecksum,
        downloadSegments = request.segments,
        adaptiveSegmentsUnmeteredOnly = request.adaptiveSegmentsUnmeteredOnly,
        downloadMaxBytesPerSecond = request.maxBytesPerSecond,
    ),
    allowedDownloadHosts = setOf("files.example.com"),
    requestHeadersProvider = { url ->
        if (url.host.equals("files.example.com", ignoreCase = true)) {
            // 只在宿主 Worker 的内存中读取 token；不要写进 DownloadRequest/Data/日志
            mapOf("Authorization" to "Bearer ${loadTokenInMemory()}")
        } else {
            emptyMap()
        }
    },
)
```

仓库提供了一个可编译的完整骨架：
[sample/.../CustomSourceAuthExample.kt](../../sample/src/main/java/io/github/releasekite/sample/CustomSourceAuthExample.kt)
（`CustomSourceDownloadScheduler`、`CustomSourceDownloadWorker`、`ExampleCredentialStore`），
包含 `DownloadRequest`→`DownloadWorkState`、目标信息持久化、Worker 内 host 白名单/首跳鉴权头、
网络策略检查与成功落盘；`ReleaseKite.initialize` 接线如下：

```kotlin
ReleaseKite.initialize(
    context = this,
    config = ReleaseKiteConfig(
        repository = "your-name/your-app",
        downloadHostAllowlist = setOf("files.example.com"),
    ),
    updateSource = mySource,
    downloadScheduler = CustomSourceDownloadScheduler(this),
)
```

安全与行为约定：

- `requestHeadersProvider` 返回的头只在每次尝试的首跳发送，重定向（哪怕是同 host）不会转发；
- token 只在宿主 Worker 的内存/安全存储读取，**禁止**写入 `DownloadRequest`、WorkManager InputData、
  `ReleaseKiteConfig` 或日志；优先使用短时 token/预签名 URL，若必须长期 token 请自行实现刷新；
- 自定义调度器必须遵守 `DownloadRequest.networkPolicy`（`UNMETERED_ONLY` 时计量网络不得开始下载）；
- 自定义 Worker 成功下载后按内置 Worker 语义写入 `SharedPrefsUpdateStore` 的
  `downloadedVersion`/`downloadedApkPath`（后台完成时还需更新/清理通知），并返回 `OUT_APK_PATH`
  或映射为 `DownloadWorkState(SUCCEEDED, apkPath=...)`；失败映射为 `UpdateFailure` 编码；
- 建议在宿主 Worker 内复用内置 `ReleaseKiteDownloadWorker`/`UpdateDownloadContract` 的输入输出键
  与通知实现作为参考；`ReleaseKite.initialize` 只负责版本检查 + 调度器接线，不再要求手动构造
  `UpdateManager`。

## Gitea / Gitee 说明

- **Gitee**：0.12.0 提供可选纯 JVM 模块 `releasekite-source-gitee`（`GiteeUpdateSource`，公开匿名/私有 query token、`attach_files`、无 digest 回退 `.sha256`、CDN 需允许 `gitee.com`+`foruda.gitee.com`），示例见
  [`samples/gitee-source/README.md`](../gitee-source/README.md)。
- **Gitea**：0.10.0 提供可选纯 JVM 模块 `releasekite-source-gitea`（`GiteaUpdateSource`），示例见
  [`samples/gitea-source/README.md`](../gitea-source/README.md)；私有资产下载仍需按本文路径 B 注入
  自定义 `downloadScheduler`。
