<div class="rk-hero" markdown>
<p align="center">
  <img src="brand/releasekite-mark.svg" alt="ReleaseKite" class="rk-hero-mark">
</p>
<h1 align="center">ReleaseKite</h1>
<p align="center" class="rk-tagline">
  以 GitHub Release 为版本源的 Android 应用内更新库<br>
  Compose 更新 UI · 安全校验 · 后台下载 · Beta / 灰度 / 强制更新
</p>
<p align="center" class="rk-actions">
  <a class="md-button md-button--primary" href="INTEGRATION.html">5 分钟接入</a>
  <a class="md-button" href="API_CONTRACT.html">API 参考</a>
  <a class="md-button" href="https://github.com/IAmKings/ReleaseKite">GitHub</a>
</p>
<p align="center" class="rk-meta">
  当前版本 v0.14.0 · MIT · minSdk 24 · JDK 21
</p>
</div>

## 为什么用 ReleaseKite

<div class="grid cards" markdown>

-   **零服务端**

    ---

    默认版本源就是公开 GitHub Release；不需要自建更新 API、后台或数据库。0.5.0 起也可选注入
    自定义 `UpdateSource` 或覆盖 GitHub API base，接入兼容的自建源。

-   **安全链闭环**

    ---

    HTTPS + host 白名单 → SHA-256 → 包名 / versionCode / 签名校验 → FileProvider →
    系统安装器；不做静默安装。

-   **后台下载可恢复**

    ---

    WorkManager 唯一任务、通知、前台服务降级、跨进程 `.part` 续传；可选自适应分片
    （Wi‑Fi/大文件/带宽估计）；Wi-Fi 中断/force-stop 后可继续下载。

-   **策略完整**

    ---

    Beta 通道、灰度分桶、强制更新、镜像/线路回退、缓存与强制逃生阈值。

-   **后台周期检查（0.11.0）**

    ---

    可选 WorkManager 周期检查（最小 15 分钟，默认仅非计量网络且电量不低），发现新版本发通知；复用自定义源/Gitea 源与强制/灰度规则。

-   **Compose 原生**

    ---

    `ReleaseKiteHost` + 更新弹窗 + 设置行/设置区；也可只用 Android 适配层或纯 JVM core 自绘。

-   **可裁剪的模块**

    ---

    `releasekite-core`（纯 JVM）、`releasekite`（Android）、`releasekite-compose`（UI）、可选 `releasekite-source-gitea`（Gitea 源）、`releasekite-source-gitee`（Gitee 源）按需引入。

</div>

## 0.14.0 亮点

- 下载自动重试与持久化：瞬时传输/限流失败按指数退避（±20% 抖动、限流 4×、可配次数与上限）自动重试；SharedPrefs `download_retry` 恢复预算与剩余延迟；先持久化后调度，旧代际不重复推进。
- Android WorkManager 延迟重试使用 `setInitialDelay` 与唯一工作 `REPLACE`；Compose 展示等待重试文案与无障碍进度描述。
- 冷启动立即暂停：Manager 缓冲首个 `RUNNING` 前的通知栏暂停，到达后按真实进度暂停、取消 Work、保存快照并通知。
- 测试 502 例（core 266 / Android 92 / Compose 102 / Gitea 21 / Gitee 21）；0.14.0 已发布并完成 Maven Central/GitHub Packages/JitPack 制品与文档站验证。

## 0.13.0 亮点

- 通知栏暂停/继续：进度通知增加「暂停」按钮，暂停态独立通知（4206）提供「继续」按钮；`UpdateNotifier` 默认兼容回调，Receiver 不导出且不携带配置/token。
- Maven Central 发布接入：五模块 `io.github.iamkings` 坐标、sources/javadoc、GPG 签名、nmcp 聚合 workflow 与本地 bundle 校验；命名空间/Secrets 已配置，USER_MANAGED 验证演练通过并丢弃后，已随 0.13.0 正式发布到 Maven Central。

## 0.12.1 亮点

- 修复 0.12.0 审查发现：Gitea/Gitee 共享 core `ReleaseSourceSupport`（JSON/资产选择/HTTP/metadata），补充 token 编码/重定向剥离/外部 metadata/`/api/v5` 归一化测试；Gitee 测试 17→21，总数 456 例（Gitee 21 例）。

## 0.12.0 亮点

- 新增可选纯 JVM 模块 `releasekite-source-gitee`：`GiteeUpdateSource` 基于 Gitee API v5，公开仓库匿名、私有可选 `access_token`；Stable 对 prerelease 做列表回退，Beta 取最高 SemVer；附件走 `attach_files`、无 digest 回退 `.sha256`、支持 `-update.json`；限流映射 403/429；附件 CDN 不支持 Range 时自动单流回退。
- 五模块发布接入 JitPack/GitHub Packages/CI/consumer smoke；测试总数 452 例（Gitee 17 例）。

## 0.11.1 亮点

- README 精简：只保留最新更新摘要，0.5.0–0.11.0 历史迁至 CHANGELOG；新增权限清单、缺失诊断与更新策略/发布命名约定。
- 权限缺失不崩溃：`POST_NOTIFICATIONS`、`REQUEST_INSTALL_PACKAGES`、`ACCESS_NETWORK_STATE`、前台服务或网络权限问题均安全降级，并输出可定位的 `ReleaseKite` 警告日志；测试总数 435 例。

## 0.11.0 亮点

- 新增可选后台周期检查：`ReleaseKite.schedulePeriodicCheck` / `cancelPeriodicCheck`，默认仅非计量网络+电量不低，最小 15 分钟；复用现有 `UpdateSource`/Gitea 源/store，后台同步可展示状态与缓存（不打断下载/安装）。
- 发现可提示新版本时发「发现新版本」通知（点击只打开应用）；强制更新优先，灰度未命中/已取消不通知；检查失败不影响下载/UI，测试总数 432 例。

## 0.10.1 亮点

- Gitea 源复用 core 安全 HTTP 客户端（统一重定向/HTTPS/host 白名单与取消立即断连），`tokenProvider` 异常/空白按无 token，Beta 全非法非 draft tag→`Parse`，Stable 拒绝 draft/prerelease。
- 测试增至 407 例（Gitea 21 例）；真实 Gitea 1.24.6 HTTPS 实例公开匿名/私有 token 验证通过，详见 [测试与验收](TESTING.md)。

## 0.10.0 亮点

- 新增可选 `releasekite-source-gitea` 模块：`GiteaUpdateSource` 支持 Gitea API v1 stable/beta（Stable 拒绝 draft/prerelease；Beta 忽略 draft 并取含 prerelease 的最高 SemVer）、可选 token、digest/`.sha256` 校验与 `-update.json` 合并。
- Gitea 作为独立可选 artifact 发布，不改变默认 GitHub 源与零服务端用法；测试总数 392 例。

## 0.9.1 亮点

- 修复 0.9.0 审查发现：完善自定义源安全/鉴权文档与示例，新增可编译鉴权调度器/Worker 骨架、自定义源校验工具与 Worker/下载器边界测试（386 例）。
- 增强自定义源接入体验：公共/预签名源可直接使用内置 Worker，私有鉴权源有完整 `downloadScheduler` 骨架。

## 0.9.0 亮点

- 自定义/私有更新源：`downloadHostAllowlist` 让内置下载器支持公共/预签名 HTTPS 资产，`HttpUpdateDownloader` 支持首跳鉴权头，`downloadScheduler` 注入支持私有鉴权源。
- 下载网络策略：`downloadNetworkPolicy` 可限制仅 Wi‑Fi/非计量网络下载，计量网络预检拦截并展示中英文提示。

## 0.8.2 亮点

- 暂停快照兼容 0.8.0 扁平与 0.8.1 嵌套格式；恢复 `PausedDownload.pausedAtMillis` 公开参数，修复升级兼容回退。
- `UpdateInfoJsonCodec` 统一驱动缓存与暂停快照编解码；清理逻辑只读 Manager 快照；补齐迁移回归测试（371 例）。

## 0.8.1 亮点

- 复审修复：暂停文件免于 7 天清理、暂停设置行展示已下载/总大小、名称/编解码/清理逻辑收敛。
- 补齐虚拟时钟 1/2/4 分片合计吞吐测试与真机验收清单，并修正限速口径。

## 0.8.0 亮点

- 下载暂停/恢复：暂停保留 `.part`/分片进度，跨进程恢复暂停态，继续后从断点续传。
- 全局限速：单流与多分片共享令牌桶，`downloadMaxBytesPerSecond` 统一控制总吞吐。
- Compose 弹窗/设置行提供暂停与继续入口，中英文资源与取消保护同步。

## 0.7.2 亮点

- 安装结果事件顺序与接收器后台落盘加固，外部自更新不再误报成功，同步安装失败事件补齐。
- 共享 ETA/安装原因文案映射，测试增至 342 例；Android 14 真机验证基础保持通过。

## 0.7.1 亮点

- 安装结果回调幂等：同一结果只发一次事件，后续细分原因可覆盖早期未知状态。
- Android 14 真机完成 PackageInstaller 成功覆盖安装与真实取消回调验证。

## 0.7.0 亮点

- 安装结果细分：区分成功、用户取消、Play Protect/系统拦截、失败与未知，Compose 中英文文案同步。
- 可选 `PackageInstaller` 会话路径与 `MY_PACKAGE_REPLACED` 完成记录；默认系统安装 Intent 行为不变。
- `UpdateManager.events` 宿主事件流与自定义 `UpdateInstaller` 注入，提供 Play In-App Updates / 无安装权限指南。

## 0.6.1 亮点

- 通知栏与设置行同步展示下载速度/ETA，未知 ETA 只显示速度。
- 更新弹窗补充准备下载提示与安装包完整性/签名校验说明，中英文资源同步。

## 0.6.0 亮点

- 下载速度与 ETA 端到端观测：Worker 单调时钟采样、WorkManager progress 透传、Compose 弹窗展示。
- 自适应分片（`downloadSegments = 0`）：非计量网络 + 文件大小 + 带宽估计决定 1..8 片；提供 `adaptiveSegmentsUnmeteredOnly` 开关。
- 单段重试上限与线路冷却回归、续传首样本速度基线修正。

## 0.5.2 亮点

- 交付守卫补全到待安装恢复与安装器挂起窗口：强类型 `DeliveryToken`、启动前后复验、旧回调不写标记/不覆盖状态。

## 0.5.1 亮点

- 新增 `UpdateDeliveryGuard`（借鉴 Sonlet `SessionGenerationGuard`）：退休 `workId` + delivery token，
  迟到下载成功不再安装，校验中切通道/新下载后的旧结果不会写 pending 或拉起安装器。

## 0.5.0 亮点

- `SafeHttpClient` 统一重定向/逐跳白名单/Range；下载器拆分但公开 API 不变。
- 取消/整体超时主动断连，覆盖建连、重定向、响应头与响应体读取。
- `UpdateManager` 单入口事件 reducer + `Effects`，状态迁移串行化、网络/校验/安装副作用在锁外。
- 可选自定义 `UpdateSource` / `releasesApiBase`；GitHub API 支持 ETag/`If-None-Match`/304；
  `UpdateStore` 新增带默认实现的 ETag 能力。
- 416 或缺失/非法 `Content-Range` 自动回退单流；损坏分片重下、校验失败清理分段。

## 5 分钟接入

```kotlin
// settings.gradle.kts
repositories {
    google()
    mavenCentral()
    maven("https://jitpack.io")
}

// app/build.gradle.kts（Maven Central，0.14.0）
implementation("io.github.iamkings:releasekite-compose:0.14.0")
// 或 JitPack：
// implementation("com.github.IAmKings.ReleaseKite:releasekite-compose:v0.14.0")
```

```kotlin
// Application：必须早于任何 manager / Host
ReleaseKite.initialize(
    context = this,
    config = ReleaseKiteConfig(
        repository = "your-name/your-app",
        apkAssetPattern = Regex(""".*-release-signed\.apk$"""),
        metadataAssetSuffix = "-update.json", // 灰度/强制需要
    ),
)

// Compose 根布局
Box(Modifier.fillMaxSize()) {
    AppContent()
    ReleaseKiteHost() // 弹窗 + 生命周期 + 通知权限
}
```

完整初始化、权限、FileProvider、R8、通知点击续装见 [接入指南](INTEGRATION.md)。

## 模块

| 模块 | 内容 | 适用 |
|---|---|---|
| `releasekite-compose` | Material3 更新弹窗、设置行/设置区、Host | 推荐；api 带入另外两层 |
| `releasekite` | WorkManager 下载、安装、通知、存储 | 只要 Android 适配，UI 自绘 |
| `releasekite-core` | 版本/策略/灰度/状态机/下载器 | 纯 JVM 或自建平台适配 |
| `releasekite-source-gitea` | Gitea API v1 Release 发现源（可选，纯 JVM） | 使用 Gitea 作为版本源 |
| `releasekite-source-gitee` | Gitee API v5 Release 发现源（可选，纯 JVM） | 使用 Gitee 作为版本源 |

## 发布侧

宿主 App 产出这样的 GitHub Release 即可：

```text
myapp-1.2.3-<sha7>-release-signed.apk
myapp-1.2.3-<sha7>-release-signed.apk.sha256
myapp-1.2.3-<sha7>-update.json        # 可选；灰度/强制需要
```

tag `v1.2.3`、`versionCode` 递增、同一签名证书是硬约束。Actions 模板、Beta/灰度/强制与
发布后自检见 [发布与资产](RELEASE_PIPELINE.md)。

## 文档与源码

- [接入指南](INTEGRATION.md)
- [API 参考](API_CONTRACT.md)
- [架构](ARCHITECTURE.md) / [安全](SECURITY.md) / [测试与验收](TESTING.md)
- [GitHub 仓库](https://github.com/IAmKings/ReleaseKite)
- [JitPack](https://jitpack.io/#IAmKings/ReleaseKite)

> ReleaseKite 源自 [ZhiBox](https://github.com/IAmKings/ZhiBox) 的更新服务（MIT），
> 行为基线与迁移对照见 [从 ZhiBox 迁移](MIGRATION_ZHIBOX.md)。
