<p align="center">
  <img src="docs/brand/releasekite-mark-512.png" alt="ReleaseKite" width="96">
</p>

<h1 align="center">ReleaseKite</h1>

<p align="center">
  以 GitHub Release 为版本源的 Android 应用内更新库<br>
  检查更新 · 更新弹窗 · 下载 · 安全校验 · 系统安装
</p>

<p align="center">
  <a href="https://jitpack.io/#IAmKings/ReleaseKite"><img src="https://jitpack.io/v/IAmKings/ReleaseKite.svg" alt="JitPack"></a>
  <a href="https://iamkings.github.io/ReleaseKite/">在线文档</a> ·
  <a href="#5-分钟接入">快速开始</a> ·
  <a href="https://github.com/IAmKings/ReleaseKite/releases">Releases</a>
</p>

ReleaseKite 把「检查更新 → 更新弹窗 → 下载 → 校验 → 安装」这一整套流程封装成可复用库。
版本源直接使用公开 GitHub Release，不需要自建更新服务：宿主 App 只需要按约定发布 APK
和可选的更新元数据，再接入少量初始化代码。

它源自 [ZhiBox](https://github.com/IAmKings/ZhiBox) 的更新模块（MIT），保留了其状态机、
安全校验、后台下载、Beta/灰度/强制更新等行为，并拆成纯 JVM、Android、Compose 三层，
可以按需使用。

## 为什么用它

- **零后端**：默认公开 GitHub Release 就是版本源，没有更新 API、数据库或额外运维；
  0.5.0 起也可以可选注入自定义 `UpdateSource` 或覆盖 `releasesApiBase` 接入兼容的自建源。
- **安全闭环**：HTTPS + host 白名单 → SHA-256 → 包名/versionCode/签名校验 → 系统安装器，
  不做静默安装。
- **后台与弱网**：WorkManager 唯一任务、通知、跨进程 `.part` 续传、可选单链接多分片并发下载（`downloadSegments`，设为 0 时按 Wi‑Fi/文件大小/带宽估计自适应）、下载速度/ETA 观测展示、镜像/线路回退。
- **后台周期检查（0.11.0）**：可选 WorkManager 周期检查（最小 15 分钟，默认仅非计量网络且电量不低），发现可提示新版本时发通知；支持自定义源/Gitea 源、强制/灰度/dismissed 与自动检查开关。
- **策略完整**：Beta 通道、灰度分桶、强制更新、缓存与失败逃生阈值。
- **Compose 原生**：自带 `ReleaseKiteHost`、更新弹窗、设置行/设置区；也可以只使用
  Android 适配层或纯 JVM core 自绘 UI。

## 0.11.0 更新

- **后台周期检查（可选）**：新增 `ReleaseKite.schedulePeriodicCheck(context, intervalMinutes, unmeteredOnly = true)` / `cancelPeriodicCheck(context)`；WorkManager 唯一周期任务（最小 15 分钟，默认仅非计量网络+电量不低），复用当前 `UpdateSource`/config/store（含 Gitea 源与自定义源）。
- **发现新版本通知**：后台检查发现可提示新版本时发通知（ID 4204，点击只打开宿主、不携带安装标记）；强制更新优先，灰度未命中/已取消不发通知；`autoCheckEnabled=false`、前台、下载/校验/待安装/暂停快照时跳过；后台检查不打断下载/安装，但同步缓存/节流与可展示状态（Available/UpToDate/RolloutPending），通知点击或回到前台即可看到结果。
- **测试**：新增 core 后台检查 16 例、Android 调度/Worker/通知 9 例；总数 **432 例**（core 233 / Android 79 / Compose 99 / Gitea 21）。

## 0.10.1 更新

- 修复 0.10.0 审查发现：Gitea 源复用 core `SafeHttpClient` 统一重定向/HTTPS/host 白名单，并在建连、响应头与响应体阶段支持取消立即断连；`tokenProvider` 抛出异常、返回空白或未提供均按无 token 处理；Beta 列表非 draft 候选 tag 全部不可解析时映射 `Parse`（部分合法取最高），Stable 拒绝 draft/prerelease；同步四模块文档/CI/skills 与通道口径。
- 测试由 392 例增至 **407 例**（core 217 / Android 70 / Compose 99 / Gitea 21）；真实 Gitea 1.24.6 HTTPS 实例公开仓库匿名与私有仓库 token 端到端验证记录见 [TESTING §4.3.1](docs/TESTING.md#431-gitea-真实实例端到端验证记录2026-12-30-0101-审查修复)。

## 0.10.0 更新

- **Gitea 可选源模块**：新增纯 JVM 可选模块 `releasekite-source-gitea`，提供 `GiteaUpdateSource`：
  支持自托管 Gitea API v1（Stable 拒绝 draft/prerelease；Beta 忽略 draft 并取含 prerelease 的最高 SemVer）、可选 `tokenProvider`
  （`Authorization: token`，仅首跳、重定向剥离）、Attachment `digest`/`.sha256` 校验与可选
  `-update.json` 合并；公共资产配置 `downloadHostAllowlist`，私有资产复用自定义鉴权下载调度器。
- **接入与发布**：新增 `samples/gitea-source/README.md` 与 INTEGRATION/API/SECURITY/TESTING 文档；
  JitPack/GitHub Packages/CI/consumer smoke 支持四模块发布；测试总数 **392 例**
  （core 217 / Android 70 / Compose 99 / Gitea 6）。

## 0.9.1 更新

- 修复 0.9.0 审查发现：补齐 SECURITY/ARCHITECTURE/skill 的 0.9.0 自定义源边界说明，修正自定义源示例的
  元数据、BETA 通道与坏 JSON 语义，新增可编译的鉴权调度器/Worker 骨架
  [`CustomSourceAuthExample.kt`](sample/src/main/java/io/github/releasekite/sample/CustomSourceAuthExample.kt)，
  并补充 Worker 网络策略/自定义源接线与下载器边界自动化测试（测试总数 386）。
- 自定义源接入示例与校验工具见 [`samples/custom-source`](samples/custom-source/README.md) 与
  [`scripts/validate-custom-source.py`](scripts/validate-custom-source.py)。

## 0.9.0 更新

- **自定义/私有更新源**：`ReleaseKiteConfig.downloadHostAllowlist` 非空时允许内置下载器访问显式列出的
  HTTPS host（路径不限 GitHub release 布局，适合 Gitee/企业内网/自建 OTA/CDN 的公共或预签名 URL）；
  `HttpUpdateDownloader` 新增 `allowedDownloadHosts` 与 `requestHeadersProvider`（鉴权头仅首跳发送、重定向剥离）；
  私有鉴权源可通过 `ReleaseKite.initialize(..., downloadScheduler = ...)` 注入自定义 Worker，无需手动装配
  整套 `UpdateManager`。默认 GitHub 模式的 host/path 白名单与镜像策略保持不变。
- **下载网络策略**：`ReleaseKiteConfig.downloadNetworkPolicy = DownloadNetworkPolicy.UNMETERED_ONLY` 时，
  Worker 在计量网络预检阶段拦截下载（不计强制失败次数、不消耗流量），`UpdatePhase.DownloadFailed.networkPolicyBlocked`
  标记并在 Compose 弹窗/设置行展示 Wi‑Fi 专属提示；默认 `ANY` 保持旧行为。
- **测试与文档**：新增自定义 host/header、网络策略、契约/facade/UI 回归，测试总数 382 例
  （core 215 / Android 68 / Compose 99）。

## 0.8.2 更新

- 兼容性修复：暂停快照兼容读取 0.8.0 扁平格式与 0.8.1+ 嵌套 `info` 格式；恢复 `PausedDownload.pausedAtMillis`
  末尾默认参数，保持 0.8.0 公开 API/构造器兼容；修复 0.8.1 升级后旧暂停态丢失的问题。
- 编码与清理收敛：`UpdateInfoJsonCodec` 统一驱动 `paused_download` 与 `cached_*` 字段编解码（缓存键名
  保持兼容）；`cleanupOldDownloadCache` 只读 Manager 暂停快照并在构造期同步种子化；下载与清理共用版本名
  清洗 helper。
- 文档与测试：补齐 `paused_download`/7 天清理说明，统一限速长期平均口径；新增 0.8.0/0.8.1 暂停快照
  迁移回归测试（371 例：core 210 / Android 66 / Compose 95）。

## 0.8.1 更新

- 复审修复：暂停快照对应版本的 `.part`/分片不再被 7 天缓存清理删除（避免 UI 显示旧字节却从 0 重下）；
  暂停态设置行展示已下载/总大小；`UpdateManager` 中止下载清理逻辑与暂停相位归一化收敛；暂停快照
  `UpdateInfo` JSON 编解码抽取 `UpdateInfoJsonCodec`；补充虚拟时钟 1/2/4 分片端到端合计吞吐测试与暂停
  文件保留测试。（0.8.1 曾移除 `PausedDownload.pausedAtMillis` 与仅覆盖暂停快照的 `UpdateInfoJsonCodec`；
  二次复审发现兼容性问题，已在 0.8.2 恢复该参数并让编解码覆盖缓存字段。）
- 文档修正：`SECURITY.md` 补充 `paused_download`；`TESTING.md` 增加 R-11/R-12 真机项；澄清限速为
  「长期平均不超过上限（允许首秒 1 秒容量突发）」，更正真机 3s 窗口采样不能作为严格上限证明的表述。

## 0.8.0 更新

- **下载暂停/恢复**：`UpdateManager.pauseDownload()`/`resumeDownload()`；暂停保留 `.part` 与分片进度，
  不弹出失败、不自动恢复；暂停快照持久化到 `UpdateStore`，冷启动恢复暂停态，继续后从已下载字节续传。
- **全局限速**：`ReleaseKiteConfig.downloadMaxBytesPerSecond`（默认 0 不限速、负数拒绝）；经
  `DownloadRequest`/Worker `max_bytes_per_second` 透传；单流、线路重试与全部分片共享一个令牌桶，
  长期平均吞吐不超过上限（桶容量为 1 秒配额，允许首秒突发）；0 值不创建限速器。
- **Compose 控制入口**：下载弹窗提供「暂停」与暂停态「继续下载」按钮，设置行显示暂停进度；
  `ReleaseKiteActions` 末尾新增可选 `onPause`/`onResume`，Host 自动接线 Manager；中英文文案同步。
- **真机验证（Android 14 / 23078PND5G）**：4 分片 + 300KB/s 限速下暂停使分片字节冻结、杀进程后
  恢复暂停态与分片、点击继续后从断点增长（4.05MB→9.75MB+）。真机限速仅作冒烟验证：3s 窗口采样
  含 adb 耗时且令牌桶允许首秒 1 秒容量突发，不能证明严格上限；严格上限由虚拟时钟测试验证。

## 0.7.2 更新

- 复审修复：`DownloadCompleted` 事件改为经 `dispatch`/`Effects` 发送，保持事件与状态迁移顺序一致。
- 安装结果接收器改用 `goAsync()` 后台落盘并捕获异常，避免主线程同步 `commit()` 与持久化失败崩溃；
  `PackageReplacedReceiver` 仅在存在 ReleaseKite 安装标记时记录成功，不再误报 Play 商店等外部更新。
- 同步 `InstallResult.Failed` 补发 `InstallFinished(FAILED)`；`dismiss()` 清理待安装记录；ETA 格式化与
  安装原因文案映射去重共享。新增 facade 注入、默认 `installMode` 装配、PackageInstaller 会话提交、
  接收器后台落盘与外部更新忽略回归测试。

## 0.7.1 更新

- 修复真机验证发现的安装结果重复消费：冷启动 `onAppEntered`/`onAppResumed` 只发出一次 `InstallFinished`。
- `InstallNotCompleted` 回前台可重新消费后续细分结果（取消/拦截/失败覆盖早期 `UNKNOWN`），并在真机完成
  `PACKAGE_INSTALLER` 成功覆盖安装、真实取消回调与拦截/失败状态注入验证。

## 0.7.0 更新

- **安装结果细分**：新增 `InstallOutcomeKind`/`InstallOutcome`，`InstallNotCompleted` 带 `reason`/`detail`，
  Compose 按用户取消、Play Protect/系统拦截、安装失败等情况展示中英文文案。
- **PackageInstaller 路径**：`installMode = UpdateInstallMode.PACKAGE_INSTALLER`（可选，默认 `LEGACY_INTENT`
  不变）通过 PackageInstaller 会话提交并接收状态回调；`MY_PACKAGE_REPLACED` 广播记录覆盖安装成功。
- **宿主事件与生态**：`UpdateManager.events` 可观测检查/下载/安装生命周期；
  `ReleaseKite.initialize(..., installer = ...)` 可注入自定义安装器；文档新增 Play In-App Updates 与
  移除 `REQUEST_INSTALL_PACKAGES` 权限变体指南。

## 0.6.1 更新

- 通知栏下载进度展示速度与 ETA（未知 ETA 只显示速度，无有效样本保持原百分比文案），中英文资源同步。
- Compose 更新行下载态展示速度/ETA；弹窗补充「正在准备下载…」与校验完整性和签名说明。

## 0.6.0 更新

- **下载观测**：`UpdatePhase.Downloading` / `DownloadWorkState` 新增下载速度与 ETA；
  Worker 用单调时钟按 1s 采样并写入 WorkManager progress，Compose 弹窗展示速度与剩余时间
  （未知 ETA 时仅显示速度）。
- **自适应分片**：`downloadSegments = 0` 启用自适应，按非计量网络、文件大小（1MiB 起 2..8 片）
  与下行带宽估计选择分片数；默认仅 Wi‑Fi/以太网自动分片（`adaptiveSegmentsUnmeteredOnly`），
  `1` 关闭、`2..16` 固定。开关经 Worker 契约透传，网络状态在任务开始时取一次快照。
- **可靠性**：自适应分片每段 2 次有限重试与线路冷却回归覆盖，续传首样本不再把已有字节计入速度。

## 0.5.2 更新

- 补全交付守卫覆盖：待安装恢复流程同样签发/校验 `DeliveryToken`，旧通道校验结果不会启动安装器。
- 安装器启动前与返回后复验 token：旧交付不写 `markInstallerLaunched`、不清 pending、不派发旧
  `InstallerLaunched`/`InstallerFailed`；`markDelivered` 统一经 `dispatch` 单入口。
- 回归测试覆盖待安装恢复切通道、安装器挂起返回 Launched/Failed 后的迟到回调。

## 0.5.1 更新

- 参考 Sonlet 的状态机守卫思路新增 **`UpdateDeliveryGuard`**：失败/取消/被替换 `workId` 的迟到
  `SUCCEEDED` 不再重新进入校验/安装；校验中切通道、新下载或失败会撤销交付 token，旧校验结果
  不会写入待安装记录或拉起安装器。
- 保留进程重启后历史 `SUCCEEDED` 按 `consumedWorkId` 去重的原语义，公开 API 不变。

## 0.5.0 更新

- **安全 HTTP 统一**：`SafeHttpClient` 统一下载器、GitHub API 与元数据的重定向、逐跳 HTTPS/host
  白名单、Range 和镜像校验；下载器拆分为 `SegmentStore`/`PartVerifier`/`SegmentDownloader`，公开 API 不变。
- **取消更及时**：取消/整体超时主动断连在途连接，覆盖建连、重定向、等待响应头与响应体读取；
  API/元数据/下载不会把取消误报为 `Network` 或默认值。
- **状态机收敛**：`UpdateManager` 改为单入口 `dispatch(Event)` + reducer，外部副作用移出状态锁，
  并发/交错回归覆盖 `startDownload`、`onWorkState`、`onAppResumed`、看门狗与检查结果。
- **更新源扩展**：`ReleaseKite.initialize(..., updateSource = ...)` / `releasesApiBase`；GitHub API
  支持 ETag `If-None-Match`/304（仍刷新 `-update.json`），`UpdateStore` ETag 方法带默认实现。
- **更稳健的边界**：Range 返回 416 或缺失/非法 `Content-Range` 时回退单流；损坏分片重下、校验失败
  清理分段。完整说明见 [CHANGELOG](CHANGELOG.md) 与 [接入指南](docs/INTEGRATION.md#21-自定义更新源--私有-api-base050)。

## 5 分钟接入

### 1. 添加依赖

```kotlin
// settings.gradle.kts
repositories {
    google()
    mavenCentral()
    maven("https://jitpack.io")
}

// app/build.gradle.kts
implementation("com.github.IAmKings.ReleaseKite:releasekite-compose:v0.11.0")
// 宿主自己的 Compose BOM/material3/activity-compose 照常声明
```

`releasekite-compose` 会通过 `api` 带入 `releasekite` 和 `releasekite-core`。如果不需要
Compose UI，只依赖 `releasekite` 即可；纯 JVM 场景使用 `releasekite-core`。

### 2. 初始化

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        ReleaseKite.initialize(
            context = this,
            config = ReleaseKiteConfig(
                repository = "your-name/your-app",
                apkAssetPattern = Regex(""".*-release-signed\.apk$"""),
                metadataAssetSuffix = "-update.json", // 启用灰度/强制；不需要可置 null
                // 下载镜像默认已内置大陆公共代理（直连失败才回退），此处无需填写
                // downloadMirrors = emptyList(), // 只走直连时显式关闭
                // downloadSegments = 4, // 可选：单链接 Range 多分片并行下载（默认 1 关闭）
            ),
        )
        // 可选：每 6 小时后台检查一次（默认仅 Wi‑Fi/以太网且电量不低；发现新版本发通知）
        // ReleaseKite.schedulePeriodicCheck(this, intervalMinutes = 360)
    }
}
```

### 3. 挂载更新 UI

```kotlin
setContent {
    MaterialTheme {
        Box(Modifier.fillMaxSize()) {
            AppContent()
            ReleaseKiteHost() // 全局弹窗 + 生命周期 + 通知权限
        }
    }
}

// 设置页
val manager = ReleaseKite.manager
ReleaseKiteUpdateRow(manager = manager)        // 一行「检查更新」
ReleaseKiteSettingsSection(manager = manager)  // 自动检查 / Beta / 线路状态
```

完整步骤、通知点击续装、FileProvider、R8 和常见问题见
[接入指南](docs/INTEGRATION.md)。可运行示例在 [`sample/`](sample/)。

## 模块

| 模块 | 内容 | 适用场景 |
|---|---|---|
| `releasekite-compose` | Material3 更新弹窗、设置区、Host | 推荐；一步接入 UI |
| `releasekite` | WorkManager 下载、安装、通知、存储 | 自绘 UI，只要 Android 适配 |
| `releasekite-core` | 版本/策略/灰度/状态机/下载器 | 纯 JVM 或自建平台适配 |
| `releasekite-source-gitea` | 可选 Gitea Release 发现源（纯 JVM，0.10.0） | 使用自托管/公共 Gitea 作为版本源 |

## 发布一个更新

宿主 App 的 GitHub Release 至少包含一个 APK；推荐同时提供 `.sha256`，需要灰度/强制时再加
`-update.json`：

```text
myapp-1.2.3-<sha7>-release-signed.apk
myapp-1.2.3-<sha7>-release-signed.apk.sha256
myapp-1.2.3-<sha7>-update.json        # 可选：灰度比例 / 强制下限
```

约定：tag 为 `v<versionName>`，`versionCode` 递增，签名证书与已安装应用一致。
发布模板、Beta/灰度/强制操作和发布后自检见 [发布与资产](docs/RELEASE_PIPELINE.md)。

## 文档

| 文档 | 内容 |
|---|---|
| [在线文档](https://iamkings.github.io/ReleaseKite/) | 文档站首页（GitHub Pages，支持搜索/深色模式） |
| [接入指南](docs/INTEGRATION.md) | 依赖、初始化、UI、权限、FileProvider、R8、FAQ |
| [API 参考](docs/API_CONTRACT.md) | 冻结 API 契约（实现与文档的唯一事实源） |
| [发布与资产](docs/RELEASE_PIPELINE.md) | 资产命名、Actions 模板、Beta/灰度/强制、镜像 |
| [架构](docs/ARCHITECTURE.md) / [安全](docs/SECURITY.md) | 模块边界、状态机、安全链、商店合规 |
| [测试与验收](docs/TESTING.md) | 自动化矩阵、门禁命令、真机验收清单 |
| [路线图](docs/ROADMAP.md) | 0.11.0 后台周期检查、0.10.1 审查修复、0.10.0 Gitea 可选源模块与历史版本归档 |
| [Gitea 源示例](samples/gitea-source/README.md) | Gitea 可选源模块接入示例与鉴权边界 |
| [自定义源示例](samples/custom-source/README.md) | 公共/私有更新源接入示例、校验工具与安全边界 |
| [从 ZhiBox 迁移](docs/MIGRATION_ZHIBOX.md) | 行为对照与迁移不变量 |

## 构建与测试

需要 JDK 21 和 Android SDK（compileSdk 36）：

```bash
# 四个模块单测
./gradlew :releasekite-core:test :releasekite:testDebugUnitTest :releasekite-compose:testDebugUnitTest :releasekite-source-gitea:test

# Debug 示例 + Release 门禁 + lint
./gradlew :sample:assembleDebug
./gradlew :releasekite:assembleRelease :releasekite-compose:assembleRelease :releasekite-source-gitea:jar :sample:assembleRelease
./gradlew :releasekite:lintDebug :releasekite-compose:lintDebug :sample:lintDebug \
          :releasekite:lintRelease :releasekite-compose:lintRelease :sample:lintRelease
```

完整门禁（含 `publishToMavenLocal` 和独立 consumer R8 冒烟）见
[`docs/TESTING.md`](docs/TESTING.md) 与 [CI workflow](.github/workflows/ci.yml)。

示例应用（`sample`）默认关闭灰度/强制元数据，避免 `versionName=0.0.1` 被真实仓库的
`minSupportedVersion` 锁死；真实接入请保留 `metadataAssetSuffix = "-update.json"`。

## AI / 自动化

仓库提供可安装的 AI skill，覆盖接入、API 使用、发布流程、维护与排障：

```bash
npx skills add IAmKings/ReleaseKite --skill releasekite -g
```

也可以直接阅读 [`skills/releasekite/SKILL.md`](skills/releasekite/SKILL.md)；安装与离线
fallback 见 [`skills/README.md`](skills/README.md)。

## English

ReleaseKite is a reusable in-app update library for Android/Jetpack Compose backed by
GitHub Releases (extracted from ZhiBox, MIT). It handles release checks, update UI,
background downloads, SHA-256/signature validation, installation and optional staged
rollout/forced updates without a backend.

```kotlin
implementation("com.github.IAmKings.ReleaseKite:releasekite-compose:v0.11.0")
```

See the [documentation site](https://iamkings.github.io/ReleaseKite/),
[integration guide](docs/INTEGRATION.md) and [release pipeline](docs/RELEASE_PIPELINE.md).

## License

[MIT](LICENSE)。本项目源自 [ZhiBox](https://github.com/IAmKings/ZhiBox)（MIT），
版权与来源声明见 [`NOTICE`](NOTICE)。
