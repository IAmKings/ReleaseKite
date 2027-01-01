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
默认以公开 GitHub Release 为版本源，不需要自建更新服务；也支持自定义 `UpdateSource`（含 Gitea / Gitee 可选模块）。
它源自 [ZhiBox](https://github.com/IAmKings/ZhiBox) 的更新模块（MIT），拆成纯 JVM、Android、Compose 三层，可按需使用。

## 为什么用它

- **零后端**：默认公开 GitHub Release 即版本源；0.5.0 起可注入自定义 `UpdateSource` 或覆盖 `releasesApiBase`，0.9.0 起支持自定义 HTTPS 下载 host，0.10.0 起提供独立 Gitea 可选源，0.12.0 新增 Gitee 可选源。
- **安全闭环**：HTTPS + host 白名单 → SHA-256 → 包名/versionCode/签名校验 → 系统安装器，不做静默安装。
- **后台与弱网**：WorkManager 唯一任务、通知、跨进程 `.part` 续传、可选多分片下载、速度/ETA 观测、镜像/线路回退；0.11.0 起可选后台周期检查，0.13.0 起通知栏支持暂停/继续，0.14.0 起下载失败按可恢复分类自动重试，并在冷启动时保留通知栏立即暂停动作。
- **策略完整**：Beta 通道、灰度分桶、强制更新、缓存/节流与失败逃生阈值。
- **权限缺失可诊断**：通知、安装、网络或前台服务权限缺失时不会让宿主崩溃，会降级执行并在 `ReleaseKite` 日志 tag 下给出可定位警告。
- **Compose 原生**：自带 `ReleaseKiteHost`、更新弹窗、设置行/设置区；也可只用 Android 适配层或纯 JVM core 自绘 UI。

## 最新更新（0.14.0）

- **跨任务下载自动重试**：`DownloadRetryPolicy` 对瞬时网络/超时/5xx/限流失败按指数退避（倍率 2、±20% 抖动、限流 4×、可配上限）自动重试，不可恢复失败不重试。新增 `downloadAutoRetryMaxRetries`（默认 2，0..5）、`downloadAutoRetryBaseDelayMs`（默认 30s）、`downloadAutoRetryMaxDelayMs`（默认 5min）配置；中间失败不弹终态失败、不增强制失败计数，手动重试重置自动预算但保留强制计数。
- **重试计划持久化与恢复**：新增 `DownloadRetryState` 与 `UpdateStore.downloadRetryState()/saveDownloadRetryState()` 兼容接口；SharedPrefs 单 key `download_retry`（schema=1，损坏/过期清理）。Init 按持久化序号、绝对截止时间与 TTL 恢复，并对齐已有 WorkInfo（WAITING/RUNNING 接管、FAILED 仅在 workId 匹配当前槽位时结算、未绑定/无 WorkInfo 才按剩余延迟重排）；先持久化再调度，旧代际/旧 workId 不重复推进。
- **Android 延迟调度与 UI**：WorkManager `enqueueDelayed` 使用 `setInitialDelay` 持久化延迟、唯一工作 `REPLACE`；Compose 弹窗/设置行新增中英文“等待自动重试（第 n 次）”文案与无障碍描述。
- **冷启动立即暂停**：通知栏暂停早于首个 `RUNNING` 到达时由 Manager 缓冲，到达后按真实进度暂停、取消 Work、保存快照并发出暂停通知；不影响 0.13.0 冷启动「继续」路径。
- 测试：当前仓库 **502 例**（core 266 / Android 92 / Compose 102 / Gitea 21 / Gitee 21），0 失败；0.14.0 已通过双轴审查、tag `v0.14.0` 与 GitHub Release 发布，并完成 Maven Central、GitHub Packages 与 JitPack 制品验证。

## 5 分钟接入

### 1. 添加依赖

```kotlin
// settings.gradle.kts
repositories {
    google()
    mavenCentral()
    maven("https://jitpack.io")
}

// app/build.gradle.kts（Maven Central，0.14.0；见 docs/INTEGRATION.md）
implementation("io.github.iamkings:releasekite-compose:0.14.0")
// 或 JitPack：
// implementation("com.github.IAmKings.ReleaseKite:releasekite-compose:v0.14.0")
// 宿主自己的 Compose BOM/material3/activity-compose 照常声明
```

> 0.14.0 已于 2027-01-01 发布；历史变更见 [CHANGELOG](CHANGELOG.md)，发布验收记录见 [ROADMAP](docs/ROADMAP.md)。

`releasekite-compose` 通过 `api` 带入 `releasekite` 和 `releasekite-core`。不需要 Compose UI 时只依赖
`releasekite`；纯 JVM 场景使用 `releasekite-core`。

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
                // downloadMirrors = emptyList(), // 默认内置大陆镜像；只走直连时显式关闭
                // downloadSegments = 4, // 可选：单链接 Range 多分片下载（默认 1 关闭）
            ),
        )
        // 可选：每 6 小时后台检查一次（默认仅 Wi‑Fi/以太网且电量不低；最小 15 分钟）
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
            ReleaseKiteHost() // 全局弹窗 + 生命周期 + 通知权限请求
        }
    }
}

// 设置页
val manager = ReleaseKite.manager
ReleaseKiteUpdateRow(manager = manager)        // 一行「检查更新」
ReleaseKiteSettingsSection(manager = manager)  // 自动检查 / Beta / 线路状态
```

完整步骤、通知点击续装、FileProvider、R8 和常见问题见 [接入指南](docs/INTEGRATION.md)。

## 权限清单与诊断

库自身在 [AndroidManifest.xml](releasekite/src/main/AndroidManifest.xml) 声明的权限如下（会合并到宿主；**不申请存储权限**）：

| 权限 | 类型 | 用途 | 缺失/拒绝时的行为（不会崩溃） |
|---|---|---|---|
| `INTERNET` | 普通权限（安装时） | 检查更新、下载资产 | 检查/下载转为 `Network` 失败；日志提示确认 `INTERNET` 未被移除 |
| `ACCESS_NETWORK_STATE` | 普通权限（安装时） | 网络预检、计量网络策略、带宽估计 | 无法读取网络状态时按「可联网、计量网络」保守降级；输出 `ACCESS_NETWORK_STATE` 警告；`UNMETERED_ONLY` 会按计量网络拦截 |
| `POST_NOTIFICATIONS` | Android 13+ 运行时权限 | 更新可用/进度/完成通知 | 通知静默不显示（下载、校验、安装继续）；输出 `POST_NOTIFICATIONS` 警告；`ReleaseKiteHost` 可请求权限 |
| `REQUEST_INSTALL_PACKAGES` | 特殊应用权限（需用户开启“安装未知应用”） | 内置安装器拉起系统安装器 | 不拉起安装器，进入 `NeedInstallPermission` 引导；输出 `REQUEST_INSTALL_PACKAGES` 警告；注入自定义 `UpdateInstaller` 后可移除（见 [INTEGRATION §5.4](docs/INTEGRATION.md#54-play-in-app-updates-与可移除-request_install_packages-的变体070)） |
| `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC` | 普通权限 + Android 14 前台服务类型 | 后台下载前台服务与进度通知 | 启动失败时捕获异常、降级为无 FGS 下载（下载/校验/待安装记录继续），输出 `FOREGROUND_SERVICE` 警告 |

补充：

- 库的 `FileProvider` 只暴露 `cacheDir/releasekite/updates/`，不写公共目录，不需要存储权限。
- **依赖合并权限**：最终宿主 manifest 通常还会合并 WorkManager 的 `WAKE_LOCK`、`RECEIVE_BOOT_COMPLETED`，以及 AndroidX 自动生成的签名级 `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`；以宿主合并后的 manifest 为准，库文档不把它们计为 ReleaseKite 自有权限。
- **诊断日志**：统一使用 Android 日志 tag `ReleaseKite`。可用 `adb logcat -s ReleaseKite` 查看；以下情况会输出 `W` 级警告：缺少 `POST_NOTIFICATIONS`/系统通知关闭、缺少 `REQUEST_INSTALL_PACKAGES`/未开启“安装未知应用”、缺少 `ACCESS_NETWORK_STATE`、检查/下载持续 `Network`、前台服务启动失败、通知渠道创建或通知发送失败。
- 权限缺失不会导致库抛异常到宿主：通知、安装、前台服务、网络读取均有降级路径；`ReleaseKite.initialize` 仍应在 `Application.onCreate` 调用（见 [INTEGRATION §5](docs/INTEGRATION.md#5-通知权限android-13)）。

## 更新策略与发布约定

完整操作与发布模板见 [发布与资产](docs/RELEASE_PIPELINE.md)；以下是客户端实际执行的规则摘要。

### 版本、tag 与 Release 文件命名

| 项 | 约定/约束 |
|---|---|
| `tag_name` | 必须是可解析 SemVer（推荐 `vX.Y.Z`，预发布如 `vX.Y.Z-beta.N`）；`versionName` 取 tag 去掉开头 `v`/`V` 后的值。**版本来自 tag，不从 APK 文件名或 Release 标题解析** |
| `versionCode` | 从 APK 内 manifest 读取，必须严格大于已安装版本；与文件名无关。`packageName` 和签名证书必须与已安装应用一致 |
| Beta 标记 | **必须把 GitHub Release 标记为 `prerelease=true`**（tag 含 `-` 时发布模板会自动 `gh release create --prerelease`）；draft 永远不参与。仅改 tag/文件名而不改 `prerelease` 标记会导致 stable 也能看到测试版 |
| APK 资产 | `apkAssetPattern` 必须**恰好命中一个**资产（默认 `.*\.apk$`，建议 `.*-release-signed\.apk$`，如 `myapp-1.2.3-<sha7>-release-signed.apk`）；0 个或多个 → `IncompleteRelease` |
| `.sha256` 资产 | 同名前缀 + `checksumAssetSuffix`（默认 `.sha256`）；Release API 的 `digest` 优先，缺失时回退该资产；`requireChecksum=true` 且两者皆无 → `NoChecksum`。内容为 hex（可带文件名） |
| `-update.json` 资产 | 可选，按 `metadataAssetSuffix`（默认 `-update.json`）匹配文件名后缀；`schema=1`，字段 `rolloutPercent`（0–100，默认 100）与 `minSupportedVersion`（可选 SemVer）；**策略只由内容决定，文件名/标题不决定灰度或强制**；缺失/拉取失败/非法时回退 100% 非强制（`metadataAssetSuffix=null` 则完全关闭） |
| 发布流程 | 先校验 tag 与模块 `versionName` 一致，再构建/签名、生成 `.sha256` 与 `-update.json`，以 draft → 上传资产 → publish 创建 Release；不要覆盖同名 tag/资产（CDN 缓存与旧 SHA 失效） |

### Beta 通道

- Stable（默认）：请求 `releases/latest`；客户端防御性拒绝 `draft`/`prerelease` 的返回（`NoRelease`）。
- Beta：请求 `releases?per_page=10`（**只取第一页**，默认 10 条），过滤 draft 后按 SemVer 取最高版本（包含 prerelease；`1.2.3-beta.1 < 1.2.3-rc.1 < 1.2.3`），返回通道按 Release 的 `prerelease` 字段标为 `BETA`/`STABLE`。
- Beta 通道可收到更高的正式版；普通稳定版必须保持 `prerelease=false`。开启 Beta 的官方客户端入口是 `ReleaseKiteConfig.betaChannelEnabled` + 设置区开关（`setChannel(BETA)`）；`betaChannelEnabled=false` 时切换会被忽略。
- Gitea/Gitee 可选源遵循相同语义：Stable 拒绝 draft/prerelease；Beta 忽略 draft 并取含 prerelease 的最高 SemVer（Gitee `latest` 可能返回 prerelease，Stable 会回退列表选择非预览版）。

### 灰度分桶（`rolloutPercent`）

- 读取 `-update.json` 的 `rolloutPercent`（默认 100；非法/缺失回退 100）；客户端使用本地持久化的随机 `installId`：
  `cohort = (sha256(installId + "|" + versionName) 前 8 字节按大端拼成 64-bit，清符号位) % 100`
- 命中条件：`rolloutPercent >= 100 || cohort < rolloutPercent`；强制更新优先于灰度。
- 未命中：不弹窗、后台通知不提示；手动检查显示 `RolloutPending`（分批推送 N%）。**0% 与 100% 是可严格验证边界**；中间比例是本地确定性抽样，无遥测上报。
- 调整比例建议**新建 tag/Release**（覆盖同名 `-update.json` 可能被 CDN 缓存）；元数据请求带 cache-buster，灰度/普通缓存 `cacheRevalidateIntervalMs`（默认 6h）后重新校验。

### 强制更新（`minSupportedVersion`）与失败逃生

- 当前版本 `< minSupportedVersion` 时进入强制态：不可取消、无「稍后」、绕过 dismissed 与灰度；后台通知同样优先提示强制版本。
- **失败逃生阈值**：`forcedEscapeFailures`（默认 3）统计进程内**连续下载失败次数**；计量网络策略拦截（`networkPolicyBlocked`）不计入；达到阈值后强制下载失败态允许「暂时退出」（`DownloadFailed.escapeAllowed=true`）。一次新的**检查成功**会清零计数，进程重启也会清零；单纯重试不会清零。
- 当前版本不低于 `minSupportedVersion` 即恢复正常更新；发布后请恢复 policy，不要依赖旧强制缓存（客户端有 `forcedCacheMaxAgeMs` 默认 24h 的过期复核与 `NoRelease` 清理）。

### 缓存、节流与失败重试

- `autoCheckIntervalMs`（默认 24h）：自动检查成功后的节流；`autoRetryIntervalMs`（默认 1h）：自动检查失败后的退避；`cacheRevalidateIntervalMs`（默认 6h）：普通/灰度缓存重新校验；`forcedCacheMaxAgeMs`（默认 24h）：强制缓存超过该年龄先联网校验（网络失败时保留强制缓存）。
- 自动检查关闭（`autoCheckEnabled=false`）时不联网、不展示普通缓存；强制缓存仍会展示；手动 `checkNow()` 始终绕过节流并取消在途自动检查。
- 服务端返回不高于当前版本或 `NoRelease` 时清缓存；切通道会清缓存、节流时间与 dismissed；已 dismissed 的版本自动提示不再打扰（手动检查与强制更新除外）。
- GitHub 源按通道持久化 ETag：有条件请求返回 304 时复用缓存，但仍重新拉取 `-update.json`（元数据失败回退 100%/非强制）。
- 后台周期检查（`ReleaseKite.schedulePeriodicCheck`，最小 15 分钟，默认仅非计量网络+电量不低）复用同一套 source/config/store/缓存与上述策略；`autoCheckEnabled=false`、前台、下载/校验/待安装/暂停快照/待安装记录存在时跳过。

## 模块

| 模块 | 内容 | 适用场景 |
|---|---|---|
| `releasekite-compose` | Material3 更新弹窗、设置区、Host | 推荐；一步接入 UI |
| `releasekite` | WorkManager 下载、安装、通知、存储 | 自绘 UI，只要 Android 适配 |
| `releasekite-core` | 版本/策略/灰度/状态机/下载器 | 纯 JVM 或自建平台适配 |
| `releasekite-source-gitea` | 可选 Gitea Release 发现源（纯 JVM，0.10.0） | 使用自托管/公共 Gitea 作为版本源 |
| `releasekite-source-gitee` | 可选 Gitee Release 发现源（纯 JVM，0.12.0） | 使用 Gitee API v5 作为版本源（公开仓库匿名，私有可选 token） |

## 发布一个更新

最小资产：一个匹配的 APK；推荐同时提供 `.sha256`；需要灰度/强制时再加 `-update.json`：

```text
myapp-1.2.3-<sha7>-release-signed.apk
myapp-1.2.3-<sha7>-release-signed.apk.sha256
myapp-1.2.3-<sha7>-update.json        # 可选：rolloutPercent / minSupportedVersion
```

tag 为 `v<versionName>`，`versionCode` 递增，签名证书与已安装应用一致；Beta 必须标 `prerelease`。
发布模板、灰度/强制操作、失败逃生和发布后自检见 [发布与资产](docs/RELEASE_PIPELINE.md)。

使用 Gitee 可选源时，APK、同名 `.sha256` 与 `-update.json` 需作为 **Gitee Release 附件**上传（源码 archive 不参与，
API 不返回 digest）；内置下载需在 `downloadHostAllowlist` 同时允许 `gitee.com` 与 `foruda.gitee.com`，
且其附件 CDN 不保证 Range（建议 `downloadSegments=1`）。详见 [Gitee 源示例](samples/gitee-source/README.md)。

## 文档

| 文档 | 内容 |
|---|---|
| [在线文档](https://iamkings.github.io/ReleaseKite/) | 文档站首页（GitHub Pages，支持搜索/深色模式） |
| [接入指南](docs/INTEGRATION.md) | 依赖、初始化、UI、权限、FileProvider、R8、FAQ |
| [API 参考](docs/API_CONTRACT.md) | 冻结 API 契约（实现与文档的唯一事实源） |
| [发布与资产](docs/RELEASE_PIPELINE.md) | 资产命名、Actions 模板、Beta/灰度/强制、镜像 |
| [架构](docs/ARCHITECTURE.md) / [安全](docs/SECURITY.md) | 模块边界、状态机、安全链、商店合规 |
| [测试与验收](docs/TESTING.md) | 自动化矩阵、门禁命令、真机验收清单 |
| [路线图](docs/ROADMAP.md) | 版本发布记录、后续候选评估与历史归档 |
| [CHANGELOG](CHANGELOG.md) | 0.5.0–0.14.0 完整变更历史 |
| [Gitea 源示例](samples/gitea-source/README.md) | Gitea 可选源模块接入示例与鉴权边界 |
| [Gitee 源示例](samples/gitee-source/README.md) | Gitee API v5 可选源接入、附件/token/Range 限制示例 |
| [自定义源示例](samples/custom-source/README.md) | 公共/私有更新源接入示例、校验工具与安全边界 |
| [从 ZhiBox 迁移](docs/MIGRATION_ZHIBOX.md) | 行为对照与迁移不变量 |

## 构建与测试

需要 JDK 21 和 Android SDK（compileSdk 36）：

```bash
# 五个模块单测
./gradlew :releasekite-core:test :releasekite:testDebugUnitTest :releasekite-compose:testDebugUnitTest :releasekite-source-gitea:test :releasekite-source-gitee:test

# Debug 示例 + Release 门禁 + lint
./gradlew :sample:assembleDebug
./gradlew :releasekite:assembleRelease :releasekite-compose:assembleRelease :releasekite-source-gitea:jar :releasekite-source-gitee:jar :sample:assembleRelease
./gradlew :releasekite:lintDebug :releasekite-compose:lintDebug :sample:lintDebug \
          :releasekite:lintRelease :releasekite-compose:lintRelease :sample:lintRelease
```

完整门禁（含 `publishToMavenLocal` 和独立 consumer R8 冒烟）见 [TESTING](docs/TESTING.md) 与
[CI workflow](.github/workflows/ci.yml)。示例应用（`sample`）默认关闭灰度/强制元数据，避免
`versionName=0.0.1` 被真实仓库的 `minSupportedVersion` 锁死；真实接入请保留 `metadataAssetSuffix = "-update.json"`。

## AI / 自动化

仓库提供可安装的 AI skill，覆盖接入、API 使用、发布流程、维护与排障：

```bash
npx skills add IAmKings/ReleaseKite --skill releasekite -g
```

也可以直接阅读 [`skills/releasekite/SKILL.md`](skills/releasekite/SKILL.md)；安装与离线 fallback 见 [`skills/README.md`](skills/README.md)。

## English

ReleaseKite is a reusable in-app update library for Android/Jetpack Compose backed by GitHub Releases
(extracted from ZhiBox, MIT). It handles release checks, update UI, background downloads,
SHA-256/signature validation, installation and optional staged rollout/forced updates without a backend.
Methods and policies are documented in the [documentation site](https://iamkings.github.io/ReleaseKite/),
[integration guide](docs/INTEGRATION.md) and [release pipeline](docs/RELEASE_PIPELINE.md).

```kotlin
implementation("com.github.IAmKings.ReleaseKite:releasekite-compose:v0.14.0")
```

## License

[MIT](LICENSE)。本项目源自 [ZhiBox](https://github.com/IAmKings/ZhiBox)（MIT），
版权与来源声明见 [`NOTICE`](NOTICE)。
