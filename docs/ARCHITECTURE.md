# ReleaseKite 架构

> 面向维护者与高级接入者。契约以 [`API_CONTRACT.md`](API_CONTRACT.md) 为准；行为不变量与
> ZhiBox 迁移对照见 [`MIGRATION_ZHIBOX.md`](MIGRATION_ZHIBOX.md)。

## 1. 定位与边界

ReleaseKite 是从 [ZhiBox](https://github.com/IAmKings/ZhiBox) 中抽取的可复用 Android
应用内更新库：默认以 **GitHub Release 为版本源**，提供「检查 → 更新弹窗 → 下载 → 校验 →
系统安装器」全链路，并支持后台下载、通知、Beta 通道、灰度分桶与强制更新；0.10.0 起提供可选纯 JVM 模块 `releasekite-source-gitea` 接入 Gitea API v1，0.12.0 起提供 `releasekite-source-gitee` 接入 Gitee API v5。

明确**不做**的事：

- 不做增量更新（bsdiff）：APK v2/v3 签名覆盖整个文件，应用内无法用 release 私钥重新签名；
- 不做服务端：默认版本信息直接来自公开仓库的 GitHub API 与 Release 资产（匿名访问）；可选 Gitea/Gitee 源由宿主注入 `tokenProvider` 支持私有仓库（Gitee 用 query `access_token`）；
- 默认 GitHub 源不做私有仓库鉴权；不做遥测、不做多 APK/ABI 选择；
- 不替代应用商店更新通道（Play 分发场景见 [`SECURITY.md`](SECURITY.md) 的合规提醒）。

## 2. 模块与依赖方向

```text
sample（:sample，io.github.releasekite.sample）
  └── releasekite-compose（:releasekite-compose，Compose UI）
        └── releasekite（:releasekite，Android 适配层）
              └── releasekite-core（:releasekite-core，纯 JVM 领域层）

releasekite-source-gitea（可选纯 JVM 模块，仅依赖 releasekite-core）
releasekite-source-gitee（可选纯 JVM 模块，仅依赖 releasekite-core）
```

| 模块 | 包 | 类型 | 职责 |
|---|---|---|---|
| `releasekite-core` | `io.github.releasekite.core` | Kotlin/JVM（无 Android 依赖） | 版本比较、模型、解析、状态机、策略/灰度/线路、下载与校验逻辑 |
| `releasekite` | `io.github.releasekite` / `io.github.releasekite.internal` | Android Library | `ReleaseKite` 门面、WorkManager 调度、SharedPreferences 存储、通知、APK 校验、系统安装器、FileProvider |
| `releasekite-compose` | `io.github.releasekite.compose` | Android Library（Compose） | 更新弹窗、更新行、设置区；双语资源；无业务逻辑 |
| `releasekite-source-gitea` | `io.github.releasekite.gitea` | Kotlin/JVM（可选，无 Android 依赖） | 0.10.0 Gitea API v1 Release 发现源 `GiteaUpdateSource`；不进入默认依赖图 |
| `releasekite-source-gitee` | `io.github.releasekite.gitee` | Kotlin/JVM（可选，无 Android 依赖） | 0.12.0 Gitee API v5 Release/附件发现源 `GiteeUpdateSource`；不进入默认依赖图 |
| `sample` | `io.github.releasekite.sample` | Android App | 可运行示例 + fake 状态 UI 走查 |

依赖是**单向**的：`core` 不依赖 `releasekite`/`compose`；`releasekite` 不依赖 Compose；
UI 模块不持有业务状态（只消费 `StateFlow` 并回调 manager 方法）。新增功能时优先落在
`core`；只有需要 Android API 时才下沉到 `releasekite`；只有影响展示时才放 `compose`。

## 3. `releasekite-core` 结构

源码位于 `releasekite-core/src/main/kotlin/io/github/releasekite/core/`：

| 文件 | 职责 |
|---|---|
| `Version.kt` | `SemanticVersion` / `parseVersion` / `isNewerVersion`（含预发布排序） |
| `ReleaseKiteConfig.kt` | `ReleaseKiteConfig`（含派生属性 `sanitizedDownloadFilePrefix`）与 `UpdateDefaults` 常量 |
| `UpdateModels.kt` | `UpdateInfo`、`UpdateFailure`、`UpdateException`、`UpdatePhase`、`UpdateUiState`、`UpdateChannel`、`UpdateTrigger`、`UpdateEvent`（0.7.0 宿主事件）、`DownloadRetryState`（0.14.0） |
| `UpdateMeta.kt` | `UpdateMeta` / `UpdateMetaParser`（`-update.json` schema 1：灰度比例、强制下限） |
| `GitHubReleaseParser.kt` | GitHub Release JSON → `UpdateInfo`；`plainTextFromMarkdown`；`.sha256` 文本解析 |
| `UpdateSource.kt` | `UpdateSource` 接口 + `GitHubUpdateSource`（stable/beta 查询、元数据拉取与镜像回退） |
| `UpdateDownloader.kt` | `UpdateDownloader` 接口 + `HttpUpdateDownloader`（白名单/重定向/镜像/续传/可选单链接多分片/SHA-256） |
| `AdaptiveSegmentPolicy.kt` | 0.6.0 自适应分片策略：非计量网络 · 文件大小分档 · 下行带宽估计 · 显式配置优先 |
| `DownloadRateLimiter.kt` | 0.8.0 令牌桶限速器（`TransferThrottle`）：单调时钟、1 秒容量突发、等待可取消、可注入时钟 |
| `UpdateStore.kt` | `UpdateStore` 接口 + `InMemoryUpdateStore`（节流、缓存、dismiss、通道、安装记录、安装结果、`download_retry` 持久化） |
| `DownloadRetryPolicy.kt` | 0.14.0 自动重试策略：失败分类、指数退避/限流 4×/±20% 抖动、TTL/状态有效性/目标一致性 |
| `UpdatePolicy.kt` | 冷启动决策纯函数（节流、缓存、强制优先、自动检查开关） |
| `UpdateRollout.kt` | 灰度分桶 `cohort` / `isEligible`、强制判定 `isForced` |
| `UpdateRoutes.kt` | `RouteHealth` + `UpdateRouteSelector`（直连/镜像线路排序、冷却、记录） |
| `UpdateSchedule.kt` | `DownloadRequest`、`DownloadWorkState`、`UpdateDownloadScheduler` 接口（含 0.14.0 `enqueueDelayed`/`currentWorkState` 默认实现） |
| `UpdateInstaller.kt` | `InstallResult`、`UpdateInstallMode`、`InstallOutcome`/`Kind`、`UpdateInstaller`、`ApkValidator` 接口 |
| `UpdateNotifier.kt` | 通知接口（渠道准备、完成通知、取消完成通知、0.13.0 暂停/取消暂停通知回调） |
| `UpdateEnvironment.kt` | 平台环境抽象（工作目录、当前版本、前后台、日志） |
| `UpdateManager.kt` | 状态机与编排：检查、下载、校验、安装结果消费、宿主事件流、缓存策略、代际/看门狗、0.14.0 自动重试状态机与冷启动暂停缓冲 |
| `UpdateFormat.kt` | 0.7.2 共享 ETA 格式化（Android 通知栏与 Compose 复用） |
| `UpdateDeliveryGuard.kt` | 下载结果交付守卫：有界退休 `workId`、强类型 `DeliveryToken` 窗口、`markDelivered`/`confirmDelivery`/`revokeDelivery`（0.5.1） |

`internal/` 下的网络 IO 辅助（如 `HttpIo.kt`）不属于公开 API，接入方不应依赖。

## 4. 抽象接口与默认实现

`UpdateManager` 的全部协作者都是接口，默认装配发生在 `releasekite` 的
`ReleaseKite.initialize(context, config)`：

| 接口 | 默认实现（`:releasekite`） | 测试替身 |
|---|---|---|
| `UpdateSource` | `GitHubUpdateSource` | fake source / Mock HTTPS |
| `UpdateDownloader` | `HttpUpdateDownloader` | fake downloader / Mock HTTPS |
| `UpdateDownloadScheduler` | `WorkManagerUpdateDownloadScheduler` | `FakeScheduler`（测试内） |
| `UpdateInstaller` | `AndroidUpdateInstaller` | fake installer |
| `ApkValidator` | `AndroidApkValidator` | fake validator |
| `UpdateStore` | `SharedPrefsUpdateStore` | `InMemoryUpdateStore` |
| `UpdateNotifier` | `AndroidUpdateNotifier` | fake notifier |
| `UpdateEnvironment` | `AndroidUpdateEnvironment` | fake environment |

0.7.0 Android 安装结果接收器：`InstallResultReceiver`（PackageInstaller 状态广播，映射为
`InstallOutcomeKind` 并写入 `SharedPrefsUpdateStore`）、`PackageReplacedReceiver`
（`MY_PACKAGE_REPLACED` 仅在存在 ReleaseKite 安装标记时记录 `SUCCESS`）；均 `exported=false`；
0.7.2 起通过 `goAsync()` 在后台线程落盘（不阻塞主线程），异常只记录日志。`UpdateManager.events` 是
`MutableSharedFlow(extraBufferCapacity=32)`，事件发射放进 `Effects`，不阻塞状态机。

可注入的底层细节：`GitHubUpdateSource(openConnection = ...)`、
`HttpUpdateDownloader(openConnection/freeBytes/mirrorPrefixes/testAllowedHosts/nowMillis/isUnmeteredNetwork/throughputHintBytesPerSecond)`、
`UpdateManager(scope/clock/...)`。这些参数用于单测（Mock HTTPS、内存 store、可控时钟），
接入方通常不需要覆盖。

## 5. 数据流

### 5.1 冷启动（AUTO）

```text
ReleaseKiteHost / Activity 首次进入
  └─ UpdateManager.onAppEntered()（每进程一次）
       └─ UpdatePolicy.decideOnLaunch(...) 纯函数决策
            ├─ ShowCached：缓存版本可更新且未被 dismiss / 强制缓存 → 直接 Available 或 RolloutPending
            ├─ Skip：自动检查关闭、成功未满 24h、失败未满 1h
            └─ Check：Checking(AUTO) → GitHubUpdateSource.fetchLatest(STABLE|BETA)
                 └─ 成功：比较版本（严格更新才提示）；拉取 -update.json 元数据
                      ├─ 可更新且命中灰度 → Available(AUTO[, forced])
                      ├─ 可更新但未命中灰度 → RolloutPending（不弹窗）
                      └─ 无更新 → UpToDate(AUTO)（静默，不打扰；自动检查失败回 Idle）
```

### 5.2 手动检查（MANUAL）

设置行/「立即检查」→ `UpdateManager.checkNow()`：取消在途检查任务、递增任务代际，
重新查询并展示结果（`UpToDate` 内联显示「已是最新」；失败内联显示可重试提示）。

### 5.3 灰度与强制元数据

- Release 资产 `*-update.json` 由发布流水线生成（见 [`RELEASE_PIPELINE.md`](RELEASE_PIPELINE.md)）；
- `GitHubUpdateSource` 拉取元数据失败/非法时回退默认值（100% / 非强制），不阻断更新；
- `UpdateRollout` 用 `sha256(installId + "|" + versionName)` 的**前 8 个字节按大端拼成
  64-bit（清符号位）后 `% 100`** 分桶，结果确定且无上报；
- `minSupportedVersion > 当前版本` 时强制更新，绕过 dismissed 与本机灰度资格。

### 5.4 下载

```text
Available → 用户「立即更新」→ UpdateManager.startDownload()
  └─ 构造 DownloadRequest（URL/大小/SHA/镜像/UA/超时/文件前缀）→ scheduler.enqueue()
       └─ WorkManagerUpdateDownloadScheduler → ReleaseKiteDownloadWorker（后台唯一任务）
            └─ HttpUpdateDownloader.download(...)（WorkManager 线程）
                 ├─ 线路计划（直连优先/镜像回退）→ 手动跟随重定向（每跳 HTTPS+host 白名单）
                 ├─ Worker 任务开始时取一次网络能力快照（互联网/非计量/下行带宽估计；下载中切换网络仅下次任务生效）
                 ├─ .part 续传（206 + Content-Range 起点一致）
                 ├─ downloadSegments>1（固定）或 =0 且自适应策略命中：Range 分段并发，segment-<i> 落盘续传，完成后重组
                 ├─ 流式 SHA-256 → 原子 rename → cacheDir/releasekite/updates/releasekite-<ver>.apk
                 └─ 结果写入 Worker output（apk_path / failure）
       └─ DownloadWorkState Flow → UpdateManager 状态机
            ├─ SUCCEEDED → Verifying → ApkValidator.validate()
            │     ├─ 前台：安装器 → Launched → Idle
            │     └─ 后台：完成通知（点击回到应用 → 自动安装）
            └─ FAILED / WAITING 超时 → DownloadFailed（可重试/关闭）
```

### 5.5 安装

1. `ApkValidator`：包名 == 当前应用、`versionCode > 当前`、签名证书集合与已安装应用一致；
2. `AndroidUpdateInstaller`：`canRequestPackageInstalls()` 检查 → 未授权返回 `PermissionRequired`；
3. 通过 `FileProvider`（`${applicationId}.releasekite.updates`）以 `content://` +
   `application/vnd.android.package-archive` 拉起系统安装器；
4. 用户从系统设置返回后 `onAppResumed` / `installDownloadedIfReady` 继续安装，已处理过的
   成功结果不会重复消费（`consumedWorkId` / `installerLaunchedVersion`）。

### 5.6 后台完成与通知

Worker 在应用不在前台时自行落盘并发出「更新已下载」通知（不依赖 Activity/Manager 存活）；
点击通知回到应用（launcher intent 带 `io.github.releasekite.extra.INSTALL_UPDATE` extra，宿主入口可
调用 `installDownloadedIfReady()` 立即续装）；通知被拒绝或不可见时，下次回到前台由
`onAppResumed` 自动续装。

### 5.7 后台周期检查（0.11.0）

```text
宿主 Application 初始化后显式调用 ReleaseKite.schedulePeriodicCheck(context, intervalMinutes)
  └─ WorkManager 唯一周期任务 releasekite-periodic-check（≥15 分钟；默认 UNMETERED + batteryNotLow）
       └─ ReleaseKitePeriodicCheckWorker.doWork()
            ├─ 未初始化 → 记录日志并 no-op success（保持周期任务）
            ├─ manager.checkForUpdateInBackground()
            │    ├─ autoCheck 关闭 / 前台 / 下载·校验·待安装·暂停快照/待安装记录 → Skipped（不联网）
            │    ├─ source.fetchLatest(store.channel) → 写节流时间戳与缓存（语义同前台检查）
            │    └─ 强制优先 → UpdateAvailable；dismissed → Dismissed；灰度未命中 → RolloutPending
            │       （后两者不通知；不发 UpdateEvent）
            ├─ 仍在后台且非下载/安装 busy：同步 UI phase（Available/UpToDate/RolloutPending/Idle）与 lastCheckAt
            │  （不发 UpdateEvent；保证通知点击回到同一进程时立即展示）
            └─ UpdateAvailable → AndroidUpdateNotifier 发「发现新版本」通知（ID 4204，点击打开宿主，不带安装标记）
               UpToDate/Dismissed/RolloutPending/NoRelease → 取消更新可用通知
```

- 后台检查通过 `UpdateManager.dispatch(BackgroundCheckCompleted)` 与前台状态机共享事件锁/缓存写入，
  不打断下载/安装；仅在非 busy 时同步可展示的 UI phase（不发 UpdateEvent），成功缓存也让下一次 `onAppEntered()` 直接展示，失败仅更新退避时间。
- 周期任务默认省电：非计量网络（可显式 `unmeteredOnly=false` 允许移动网络）+ 电量不低；系统 Doze/厂商
  省电策略仍可延后实际执行时间；不提供实时推送/服务端。
- 宿主必须在 `initialize` 后调用调度 API；Worker 复用全局 manager（含自定义 `UpdateSource`/Gitea 与 Gitee 可选源/store）。
- 后台结果事件携带开始时的 `channel` 与 `taskId`：在途期间切通道或启动前台/手动检查会使旧结果直接丢弃，
  不写缓存/时间戳/UI；回到前台后旧结果也丢弃且无副作用（避免覆盖更新结果）。
- 通知清理：Manager 在 dismiss、关闭自动检查、切换通道、前台检查完成、开始/恢复下载、后台下载完成时调用
  `notifier.cancelUpdateAvailable()`；Worker 返回 `Skipped` 也取消旧「发现新版本」通知（默认 no-op 保持自定义
  notifier 兼容）。
- 0.13.0 通知栏下载控制：进度通知 4201（Worker/FGS 所有）带「暂停」Action；Manager 在进入暂停态时通过
  `UpdateNotifier.notifyDownloadPaused()` 发送独立暂停通知 4206（不随 Work 取消而消失），并在继续、取消、
  切通道、新检查、Init 失效时 `cancelDownloadPaused()`；Init 恢复暂停快照时重新发送 4206。通知 Action 使用
  显式 `PendingIntent.getBroadcast` 指向 `DownloadControlReceiver`（`exported=false`），只携带 action 常量，
  接收器仅调用已初始化的全局 Manager；未初始化时记录日志并安全忽略，不从 Intent 重建配置。

### 5.8 下载自动重试与冷启动暂停（0.14.0）

- `DownloadRetryPolicy`（core）统一失败分类：`Network`/`Timeout`/HTTP 5xx/408/425/429/`rateLimited` 可重试；指数退避 `min(maxDelay, baseDelay×2^(n-1)×(rateLimited?4:1))` 叠加 ±20% 抖动并夹紧；负责 TTL、状态有效性与目标一致性判断。
- `DownloadRetryState`（`info`、`channel`、`autoRetryNumber`、`nextRetryAtMillis`、`updatedAtMillis`）通过 `UpdateStore.downloadRetryState()/saveDownloadRetryState()` 持久化；Android `SharedPrefsUpdateStore` 写入 `download_retry` 单 key JSON（schema=1），非法 key 读取时清除。Manager 先写状态再调用 `enqueueDelayed`，并用 generation/epoch 丢弃旧写回与旧回调；Init 按持久化序号与剩余延迟恢复，并通过 `UpdateDownloadScheduler.currentWorkState()` 对齐已有 WorkInfo（WAITING/RUNNING 接管、FAILED 仅在持久化 `workId` 与 WorkInfo 匹配时按当前槽位结算、未绑定/不匹配或按剩余延迟重排；`workId` 在入队回调返回前同步 commit），TTL 失效或目标/暂停/待安装冲突时清理。
- `UpdateManager` 将可重试失败转为有限重试：中间失败不发 `UpdateEvent.DownloadFailed`、不增强制失败计数；超预算/不可重试才进入终态并计一次。恢复/新下载/切通道/dismiss/暂停/网络策略/手动 retry 按 M0 规则清理或重置预算。
- Android `WorkManagerUpdateDownloadScheduler.enqueueDelayed` 使用 `setInitialDelay` 持久化延迟、唯一工作 `REPLACE`、target 绑定与按 workId/唯一工作取消；延迟任务的 `WAITING` 不被当作启动看门狗。`UpdatePhase.Downloading` 末尾追加可选 `autoRetryNumber`/`nextRetryAtMillis`，Compose 展示等待重试状态并同步无障碍描述。
- `UpdateManager.pendingPause` 缓冲冷启动首个 `RUNNING` 前的通知栏暂停；`RUNNING` 到达后以真实进度暂停、取消 Work、保存 `PausedDownload` 并通知。新下载/恢复/dismiss/切通道/终态清理缓冲，不改变 `DownloadControlReceiver` 的安全边界。

## 6. 状态机

`UpdatePhase` 是 UI 的唯一数据源（`UpdateUiState.phase`）：

```text
Idle ──checkNow/onAppEntered──▶ Checking(trigger)
Checking ──▶ Available(trigger, info[, forced])      // 发现严格更新的新版本
Checking ──▶ UpToDate(trigger, versionName)           // 手动检查时内联展示
Checking ──▶ CheckFailed(trigger, failure)            // 手动检查失败展示；自动检查静默回 Idle
Available ──startDownload──▶ Downloading(info, downloaded, total)
Available ──dismiss──▶ Idle（记录 dismissedVersion，自动提示不再打扰）
Available ──rollout 未命中──▶ RolloutPending(info, rolloutPercent)
RolloutPending ──后续刷新命中/灰度调整──▶ Available
Downloading ──进度回调──▶ Downloading
Downloading ──Worker SUCCEEDED──▶ Verifying
Downloading ──Worker FAILED/超时──▶ DownloadFailed(info, failure[, forced, escapeAllowed])
Verifying ──校验通过且前台──▶ 拉起安装器 → Idle
Verifying ──校验通过且后台──▶ 通知；回到前台自动安装
Verifying ──校验失败──▶ DownloadFailed(info, ApkInvalid/...)
安装器 ──无安装权限──▶ NeedInstallPermission(info) ──授权后 onAppResumed──▶ 拉起安装器
```

关键不变量：

- **取消规则**：`Downloading` / `Verifying` 阶段弹窗不可取消（无按钮、返回键/点外部无效）；
  `Available` / `DownloadFailed` / `NeedInstallPermission` 可关闭；强制更新在
  `escapeAllowed == false` 时不可取消（下载连续失败达到阈值后允许「暂时退出」）。
- **任务代际**：检查任务用递增 taskId；手动检查取消旧任务并丢弃旧结果。
- **下载归属**：`DownloadWorkState.workId` 标识任务；旧任务回调不得覆盖新任务状态；
  `DownloadWorkState.Status.WAITING` 启动 20s 看门狗，避免 WorkManager ENQUEUED 卡死。
- **成功去重**：`consumedWorkId` / `installerLaunchedVersion` 持久化，重复 SUCCEEDED、
  取消系统安装后重启都不会重复拉起安装器。
- **冷启动保护**：`Downloading` / `Verifying` / `NeedInstallPermission` 状态不会被
  「检查更新」或缓存展示覆盖；历史 FAILED/CANCELLED 只在本进程跟踪的任务上展示。
- **单入口 reducer（0.5.0）**：`UpdateManager` 的所有 UI/代际/看门狗/入队/安装标记迁移经
  `dispatch(Event)` 在 `transitionLock` 内由 `reduce` 串行执行；网络（`UpdateSource`）、APK 校验
  （`ApkValidator`）与安装器（`UpdateInstaller`）等挂起/磁盘副作用只在 reducer 外运行，完成后把
  结果作为新的 `Event` 调回 `dispatch`。这样 `startDownload` 的入队绑定仍是同步回调且不会与
  `onWorkState`/`onAppResumed`/看门狗/检查结果发生丢更新或覆盖新代际。
- **结果交付守卫（0.5.1，借鉴 Sonlet `SessionGenerationGuard`）**：`UpdateDeliveryGuard` 维护
  有界退休 `workId` 集合与强类型 `DeliveryToken` 窗口。失败/取消/被替换任务的迟到 `SUCCEEDED` 直接忽略；
  SUCCEEDED 与待安装恢复两条异步路径都签发 token，切通道/新下载/失败会 `revokeDelivery()`；
  `markDelivered(token)` 只能经 `dispatch` 事件调用，且安装器启动前/返回后都复验 token（旧交付不写
  pending、不写 `markInstallerLaunched`、不派发旧终态），通知/安装终态用 `confirmDelivery()` 关窗，
  避免旧校验/旧安装回调覆盖新通道状态。进程重启后守卫为空，历史 SUCCEEDED 仍由 `consumedWorkId` 去重。

## 7. 线程模型

| 执行体 | 线程/调度器 | 职责 |
|---|---|---|
| `UpdateManager` | `CoroutineScope(SupervisorJob() + Dispatchers.IO)` | 单一状态写者；编排检查/下载/安装 |
| `GitHubUpdateSource` | `Dispatchers.IO` | 阻塞 `HttpURLConnection` 请求 |
| `HttpUpdateDownloader` | `Dispatchers.IO` | 阻塞下载、SHA-256、文件操作 |
| `ReleaseKiteDownloadWorker` | WorkManager 线程 | 后台下载，结果写 Worker output |
| Worker 进度采样 | 协程 ticker（1s） | 单调时钟估算 `bytesPerSecond`/`etaSeconds` 并写入 progress Data；通知栏与 Compose 展示 |
| `UpdateDownloadScheduler.observe()` | WorkManager `getWorkInfosForUniqueWorkFlow` | 以 `WorkInfo` 为唯一持久化状态源 |
| `UpdateInstaller.install()` | 实现内部切 Main/IO | `LEGACY_INTENT` 的 `startActivity` 在主线程；`PACKAGE_INSTALLER` 的会话写入在 IO；状态回调由 `InstallResultReceiver`/`PackageReplacedReceiver` 写 store，Manager 回前台/冷启动消费 |
| `UpdateNotifier` | 主线程（`NotificationManager` 可在任意线程，但保持主线程调用） | 通知渠道/进度/完成 |
| UI（Compose） | Main | `collectAsState()` 订阅 `StateFlow`，回调 manager 方法 |

- 状态只通过 `MutableStateFlow` 更新；所有迁移经 `dispatch(Event)` 单入口串行化（`transitionLock`），
  挂起/磁盘副作用在锁外执行，结果以事件回送；UI 线程不做 IO。
- 下载器/源的重定向、HTTPS、host 白名单与 Range 统一由 `SafeHttpClient` 处理（可选 Gitea/Gitee 源同样复用它）；
  `openFollowingRedirects` 的每一跳 `responseCode` 通过 `responseCodeCancellable()` 监听取消，单流/分片/
  `.sha256`/源响应体（`readBody` 内部 `readLimited`）读取再通过 `withDisconnectOnCancel` 监听；取消或整体
  超时在连接/等响应头/读 body 任阶段都立即 `disconnect` 在途连接。
- `UpdateManager.dispatch(Event)` 在 `eventLock` 内先抓取 `StoreSnapshot`（store 读取/首次 `installId`
  生成/节流统计解析均在 `transitionLock` 外），再在 `transitionLock` 内只执行 `reduce` 并收集
  `Effects`，释放状态锁后按事件顺序执行外部副作用（store 写、notifier、scheduler.cancel、日志、
  文件删除）。reducer 内不再执行磁盘/外部 I/O；`eventLock` 保持事件及副作用全局有序，
  `transitionLock` 仅保护内存状态。
- `ReleaseKite.onForeground()/onBackground()`（由 `ReleaseKiteHost` 生命周期驱动，内部引用计数）
  维护 `UpdateEnvironment.isAppForeground`，决定下载完成后「自动安装」还是「发通知」；
  计数语义保证多 Activity 重叠时不会因某个 Activity 先 onStop 而误判后台。
- 阻塞操作都有超时（API connect/read、下载整体超时、20s 下载看门狗），避免主线程/状态卡死。

## 8. 为什么 core 是纯 JVM

1. **测试即回归**：ZhiBox 的 94 个更新用例已全部迁移为自动化测试：其中 **82 个纯 JVM
   用例**（core：fake store/installer/source + Mock HTTPS，无 Robolectric/真机，秒级跑完），
   其余 12 个是 Android/UI 专属用例（`:releasekite` 的 SharedPrefs 2 个、`:releasekite-compose`
   的弹窗 10 个，均用 Robolectric）。更新逻辑（版本/策略/灰度/状态机）由纯 JVM 用例守住，
   这是它能被持续回归的前提。多轮深审后又补充了 408 个用例（并发/安全 URL 负向/
   verify 竞态/状态管道恢复/FGS 降级/target 绑定与恢复/前后台引用计数/取消规则/
   Host 生命周期/多分片下载/取消断连（含建连、响应头与源 body）/并发 Mock 服务端/单入口
   reducer/ETag 条件请求与 304 元数据刷新/ETag 仅首跳与缓存接受后提交/交付守卫与迟到 workId
   隔离/待安装恢复与安装器挂起窗口 token 复验/下载速度与 ETA 采样/自适应分片策略等），当前总计
   **502**（core 266 / Android 92 / Compose 102 / Gitea 21 / Gitee 21）。
2. **边界由编译器强制**：`core` 不引入 Android 依赖，任何误用 `Context`/`PackageManager`
   的代码在编译期就失败，避免平台细节渗透进领域层。
3. **可移植性**：版本比较、Release JSON 解析、灰度分桶、线路选择、下载协议（含 SHA/重定向/
   续传）都只依赖 `java.*`；将来可以复用到桌面端、CI 校验工具或服务端发布检查。
4. **可注入性**：所有 IO 与平台能力以接口/函数参数暴露（`openConnection`、`freeBytes`、
   `clock`、`UpdateStore`…），单测可以构造确定性的失败场景（超时、坏 JSON、SHA 不符、
   历史 FAILED 回放等）。

代价：无法直接在 core 里使用 `Context/PackageManager/WorkManager/Notification`。对策是把
这些能力定义为最小接口（`UpdateEnvironment`/`UpdateInstaller`/`UpdateNotifier`/
`UpdateDownloadScheduler`），Android 实现全部集中在 `:releasekite`，并由
`ReleaseKite.initialize` 完成默认装配。

## 9. 生命周期与初始化

```text
Application.onCreate()
  └─ ReleaseKite.initialize(context, config)   // 只调用一次
       ├─ 读取 packageManager 的 versionName / longVersionCode
       ├─ 组装默认实现（source/downloader/scheduler/store/validator/installer/notifier/environment）
       └─ new UpdateManager(...)
  └─ 可选：ReleaseKite.schedulePeriodicCheck(context, intervalMinutes)  // 0.11.0 后台周期检查

Activity（或根 Composable）
  └─ ReleaseKiteHost()
       ├─ onAppEntered()   // 每进程一次：冷启动检查/缓存展示
       ├─ onAppResumed()   // 回到前台：通知被拒续装、权限返回续装
       ├─ 前后台通知       // ReleaseKite.onForeground()/onBackground()
       └─ 通知权限请求     // Android 13+ POST_NOTIFICATIONS（requestNotificationPermission=true）
```

`ReleaseKiteHost` 必须在应用根布局挂载一次；`ReleaseKite.manager` 只能在 initialize 之后访问。

## 10. 扩展点

- **配置层**：`ReleaseKiteConfig` 覆盖仓库、资产正则、校验/元数据后缀、镜像、UA、超时、
  自动检查/重试间隔、强制缓存时长等（见 [`API_CONTRACT.md`](API_CONTRACT.md) §1.1）。
- **高级装配**：`UpdateManager` 构造器公开，可注入自定义 `UpdateSource`/`UpdateStore`/
  `UpdateDownloadScheduler`/`UpdateInstaller` 等实现（注意：`UpdateManager` 构造器没有
  `downloader` 参数，下载由 `UpdateDownloadScheduler` 的 Worker 负责）。`ReleaseKite.initialize`
  也可直接传 `updateSource`、`releasesApiBase`、`installer` 或 0.9.0 起的 `downloadScheduler`
  （`downloadScheduler` 用于私有/鉴权源的自定义 Worker；公共或预签名 HTTPS 资产配置
  `downloadHostAllowlist` 后可直接复用内置 Worker/下载器）。默认 `HttpUpdateDownloader` 保持
  GitHub release 资产路径/镜像白名单，不附带鉴权头；自定义源模式见 §14.3。GitHub 源支持 ETag/304 条件请求，
  `UpdateStore` 的 ETag 方法有默认实现，旧自定义存储无需改动即可编译。
- **Gitee 可选源**：0.12.0 起独立模块 `releasekite-source-gitee` 提供 `GiteeUpdateSource`（Gitee API v5：Stable 对 latest prerelease 回退列表、Beta 按 desc 最高 SemVer、`attach_files` 无 digest 回退 `.sha256`；公开匿名/私有可选 query `access_token`；复用 `SafeHttpClient`）。
- **后台周期检查**：0.11.0 起 `ReleaseKite.schedulePeriodicCheck(context, intervalMinutes, unmeteredOnly)`
  注册 WorkManager 周期任务，检查复用当前 `UpdateSource`/config/store；`cancelPeriodicCheck(context)`
  取消。后台检查不打断下载/安装，但在应用后台且非 busy 时同步可展示的 UI phase 与缓存（不发 UpdateEvent），使通知点击/回到前台立即生效；通知由 `AndroidUpdateNotifier` 的更新可用通知（ID 4204）负责。
- **UI 定制**：`ReleaseKiteDialogStyle`（形状/容器色）与 `ReleaseKiteActions` 回调；
  也可以不用 `ReleaseKiteHost`，自行根据 `manager.state` 渲染（`ReleaseKiteUpdateDialog`
  是无状态的）。

## 11. 可观测性

- 唯一对外状态是 `UpdateManager.state: StateFlow<UpdateUiState>`：阶段、当前版本、上次检查
  时间、自动检查/通道开关、线路健康、强制逃生状态；
- `UpdateStore.routeHealth()` 记录直连/镜像的成功/失败/冷却，不额外发探测请求；
- 日志经 `UpdateEnvironment.log(...)`，`releasekite` 默认写 Logcat；
- **无遥测、无上报**：`installId` 只在本地用于灰度分桶。

## 12. 已知边界

- 默认 GitHub 源与可选 Gitea/Gitee 源均只选择**单 APK 资产**（多 APK 资产视为 `IncompleteRelease`，失败安全）；
- 灰度分桶是确定性的本地抽样，无法证明真实用户覆盖比例（0%/100% 是可验证边界）；
- 强制更新在完全离线时只能「失败 3 次后暂时退出」，无法强制联网；
- GitHub 匿名 API 限流 60 次/小时/IP，客户端不做绕过；默认源会发送 ETag 条件请求以节省配额；
- 0.11.0 后台周期检查是宿主显式启用的可选 WorkManager 周期任务：最小间隔 15 分钟，默认仅非计量网络且
  电量不低；实际触发受系统 Doze/厂商省电策略影响，不保证准确时刻，也不提供服务端实时推送；
  宿主须在 Application 调用 `initialize`，Worker 依赖主进程全局 manager（多进程宿主仍须遵守
  §6.2/§12 的主进程约束）。检查失败只记录尝试时间/日志，不发失败通知。
- 可选 Gitee 源（`releasekite-source-gitee`）：公开仓库 API/附件匿名访问（实测限流约 60 次/小时，无 ETag/304）；
  私有仓库可选 query `access_token`；Gitee 附件 CDN（`gitee.com` → `foruda.gitee.com`）当前不保证 Range，
  多分片/断点续传自动回退单流；私有资产下载仍需宿主自定义 `downloadScheduler`；Gitee `latest` 可能返回
  prerelease，Stable 由源内回退列表选择非预览版。
- 默认 GitHub 源不内置私有仓库鉴权/企业内网 API 鉴权：可通过 `ReleaseKite.initialize(updateSource = ...)`
  注入自定义 `UpdateSource` 或覆盖 `releasesApiBase`（仅改变版本发现 API host）；0.9.0 起下载层支持
  显式 `downloadHostAllowlist` 的自定义 HTTPS 源（路径不限 GitHub release 布局、禁用内置镜像），或通过
  `downloadScheduler` 注入自定义 Worker + `HttpUpdateDownloader.requestHeadersProvider`（鉴权头仅首跳、
  重定向剥离）；默认 GitHub 模式仍保持原 host/path/镜像白名单与匿名 API。

## 13. 0.5.0 架构决策（Should 评估）

- **`UpdateStore` 接口拆分**：暂不在 0.5.0 破坏性拆分。`cachedEtag`/`saveCachedEtag` 采用带默认
  实现的接口方法扩展，验证了「可选能力 + 旧实现兼容」的路径；后续若按检查/安装/线路读写拆接口，
  应先提供适配旧 `UpdateStore` 的兼容层与迁移期，预计 0.6.0 之后再评估。
- **OkHttp/HTTP2 迁移**：本版不切换依赖。`SafeHttpClient` 已统一重定向/白名单，`withDisconnectOnCancel`
  通过主动断连补齐阻塞读取消；继续使用平台 `HttpURLConnection` 可避免新增依赖、APK 体积与
  TLS/cleartext 配置矩阵。待自适应分片/连接复用成为实际瓶颈时，再做单独 POC 并评估连接池收益。

## 14. 0.8.0 架构决策（M0：暂停/恢复与全局限速）

> 状态：M0 设计评审完成；M1（暂停/恢复状态机与持久化）、M2（全局限速）与 M3（Compose 控制入口）已实现；以下约定以不破坏 0.7.2 公开 API 源码兼容为前提。

### 14.1 暂停/恢复状态机

- **模型**：`UpdatePhase.Downloading` 末尾追加 `paused: Boolean = false`（位于 `bytesPerSecond`/
  `etaSeconds` 之后，默认 `false`），不新增 `UpdatePhase`/`UpdateEvent` sealed 子类；暂停态通过同一个
  `Downloading` 类型表达，避免破坏宿主的穷举 `when`。
- **暂停快照**：core 新增 `data class PausedDownload(val info: UpdateInfo, val downloadedBytes: Long = 0L,
  val totalBytes: Long = info.apkSizeBytes, val pausedAtMillis: Long = 0L)`；`pausedAtMillis` 位于末尾并
  默认 0，保留 0.8.0 公开构造器兼容（0.8.1 曾误删，0.8.2 二次复审后恢复）。`UpdateStore` 增带默认实现的
  `pausedDownload()` / `savePausedDownload(paused: PausedDownload?)`；`InMemoryUpdateStore` 与
  `SharedPrefsUpdateStore` 实现（键 `paused_download` 写入 `releasekite_update`；`SharedPrefs` 读取兼容
  0.8.0 扁平 JSON 与 0.8.1+ 嵌套 `info` JSON，写入统一嵌套格式；旧自定义 Store 默认不持久化，但 Manager
  内仍保持暂停快照，进程内暂停/恢复可用）。
- **共享字段编解码**：`UpdateInfoJsonCodec` 集中定义 `UpdateInfo` 字段（JSON 键、`cached_*` 键、类型与
  读取器），同时驱动 `paused_download` 与缓存字段的编码/适配；解码集中在该 codec 内。缓存键名保持既有
  `cached_*` 布局，避免多处手写字段清单漂移。
- **状态迁移**：
  - `pauseDownload()` 仅在 `phase is Downloading && !paused` 时生效：记录当前位置快照（`downloadedBytes`/
    `totalBytes`；速度/ETA 归零）、递增 `downloadGeneration`、取消当前 Work（保留 `.part`/`.segments`）、
    取消看门狗、标记 `downloadActiveInProcess=false`、清理 `activeDownloadWorkId`，状态切为
    `Downloading(info, downloaded, total, bytesPerSecond=0, etaSeconds=-1, paused=true)`；不触发失败弹窗、
    不写安装记录。
  - **迟到事件隔离**：暂停会使旧代际失效；旧 Work 的 WAITING/RUNNING/FAILED/CANCELLED 不得覆盖暂停态，
    也不得取消新代际任务。暂停发生前尚未绑定 workId 的入队在 `BindWork`/`AfterEnqueue` 中按旧代际拒绝
    并取消其自身任务。
  - `resumeDownload()` 仅在暂停态且存在快照时生效：按当前 `ReleaseKiteConfig`（含 `downloadSegments`/
    `downloadMaxBytesPerSecond`）与快照中的 `UpdateInfo` 构造新 `DownloadRequest`，代际 +1，状态切回
    `Downloading(paused=false, downloadedBytes=快照字节, ...)` 并重新武装看门狗；新任务 WAITING/RUNNING
    到达前保留暂停快照，首个 WAITING/RUNNING/终态确认后清除；重复调用/无暂停快照时为 no-op。
  - **跨进程恢复**：`Event.Init`/`onAppEntered` 读取 `store.pausedDownload()`；若目标版本已不高于当前版本
    则清理快照，否则恢复 `Downloading(paused=true, ...)`，暂停态同样阻止冷启动检查/重复入队覆盖；
    用户须显式 `resumeDownload()`（不自动恢复下载）。`startDownload()`/切换通道/新检查产生新目标/
    `dismiss` 清理暂停快照；通道切换同时取消可能存在的旧 Work。
  - **保留进度**：单流 `.part` 与分片 `segment-<i>` 在取消时保留（现状已支持），且 `cleanupOldDownloadCache`
    跳过暂停快照对应版本（覆盖 7 天过期规则）；恢复时 Worker 复用既有
    续传逻辑，不删除半包；若配置变更导致分片 plan 资产身份/分段数不匹配，按现有 SegmentStore 规则
    重新规划（不静默混用旧分片）。Worker 取消路径负责清理前台进度通知（`cancelProgress()`），不留僵尸通知。
  - **通知/错误语义**：暂停不是 `DownloadFailed`/`Cancelled` 错误；`retry` 仅作用于失败态，暂停态由
    `resumeDownload` 驱动；`UpdateEvent` 不新增类型，宿主通过 `state.phase` 的 `paused` 字段感知。

### 14.2 全局下载限速

- **配置与契约**：`ReleaseKiteConfig` 末尾新增 `downloadMaxBytesPerSecond: Long = 0L`（0=不限速；构造时
  `require(value >= 0)`）；`DownloadRequest` 末尾新增 `maxBytesPerSecond: Long = 0L`；Worker input 新增
  `max_bytes_per_second`（缺省 0），Worker 重建配置时透传。旧任务缺少 key 时保持不限速。
- **令牌桶**：core 内部 `DownloadRateLimiter`（令牌桶）按 `rate = downloadMaxBytesPerSecond` 初始化；
  容量/突发取 1 秒配额（首秒可突发，长期平均不超过上限），以单调时钟补充令牌。读取 APK 响应体每块前/
  后（按实际读取字节）申请配额，不足时挂起等待（`delay` 可被取消/超时中断）；等待期间不持状态锁。
- **共享粒度**：一次 `HttpUpdateDownloader.download()` 创建/持有一个限速器实例，单流尝试、线路重试与
  `SegmentDownloader` 的所有并发分片共用同一实例，保证多分片长期平均吞吐不超过上限（容量 1 秒配额允许首秒突发）；`.sha256`/元数据等
  小文件请求不限速。`downloadMaxBytesPerSecond=0` 时不创建限速器、不增加延迟/内存分配；负数在配置
  构造期拒绝。
- **可测试性**：限速器的单调时钟与挂起等待函数可注入（测试用虚拟时钟/调度器，生产默认
  `System.nanoTime` + `delay`），以确定性验证稳态速率、突发上界、多片共享、取消/超时与 0 值快速路径。
- **观测**：速度采样仍由 Worker `TransferSampler` 基于实际接收字节与单调时钟计算；限速后速度/ETA 自然
  反映限速值，不额外改写进度契约。暂停/恢复后首个采样窗口仍按 0.6.0 的「首个进度作为基线」规则处理。

### 14.3 0.9.0 自定义下载源与网络策略

- **自定义/私有源**：`ReleaseKiteConfig` 末尾新增 `downloadHostAllowlist: Set<String> = emptySet()`；
  非空时进入自定义源下载模式：`HttpUpdateDownloader` 以该集合替代 GitHub `/<repository>/releases/download/`
  路径校验与默认 GitHub host 白名单，只接受 HTTPS 同集合 host（重定向亦同），并禁用内置 GitHub 镜像前缀；
  空集合保持既有 GitHub 安全边界。公共/签名 URL 源可只配置白名单 + 自定义 `UpdateSource`，沿用内置
  WorkManager/Worker；私有鉴权源通过 `ReleaseKite.initialize(..., downloadScheduler = ...)` 注入自定义
  调度器/Worker，`HttpUpdateDownloader` 新增 `allowedDownloadHosts` 与 `requestHeadersProvider`（请求头
  每次尝试仅首跳发送、重定向剥离，避免凭证泄漏；空集合时保持 GitHub 模式且不附加请求头）。
- **网络策略**：`ReleaseKiteConfig`/`DownloadRequest` 末尾新增 `downloadNetworkPolicy`/`networkPolicy`
  （`DownloadNetworkPolicy.ANY` 默认、`UNMETERED_ONLY`）；Worker input `network_policy`（缺省 ANY）透传。
  Worker 在版本检查/网络预检后、启动 FGS 前判断 `UNMETERED_ONLY && !network.isUnmetered`，直接返回
  `failureData(UpdateFailure.Network, networkPolicyBlocked=true)`；不启动 FGS、不写下载字节或待安装记录。
  `UpdateDownloadContract` 输出 `network_policy_blocked`，`DownloadWorkState`/`UpdatePhase.DownloadFailed`
  末尾新增 `networkPolicyBlocked: Boolean = false`（不新增 sealed 子类）；Manager 不将该拦截计入
  `downloadFailureCount`（不影响强制更新逃生阈值），Compose 弹窗/设置行按该标记展示 Wi‑Fi 专属文案。
  自定义 `UpdateDownloadScheduler` 必须读取并遵守 `DownloadRequest.networkPolicy`。
- **兼容边界**：`downloadNetworkPolicy`/`downloadHostAllowlist` 位于配置末尾带默认值；新增字段/参数位于末尾并带默认值：`DownloadRequest`、`DownloadWorkState`、`UpdatePhase.DownloadFailed`均在末尾并带默认值；旧任务
  缺省 key 视为 ANY/空集合，不改变既有 GitHub 默认行为与镜像策略。

### 14.4 API 兼容与测试边界

- 公开构造器/数据类只在末尾追加带默认值的参数：`UpdatePhase.Downloading.paused`、
  `ReleaseKiteConfig.downloadMaxBytesPerSecond`、`DownloadRequest.maxBytesPerSecond`、
  `ReleaseKiteActions.onPause/onResume`、`PausedDownload.pausedAtMillis`（0.8.1 误删，0.8.2 恢复）、
  `ReleaseKiteConfig.downloadNetworkPolicy/downloadHostAllowlist`、`DownloadRequest.networkPolicy/downloadHostAllowlist`、
  `DownloadWorkState.networkPolicyBlocked`、`UpdatePhase.DownloadFailed.networkPolicyBlocked`；
  `UpdateStore` 新方法默认实现；不新增 sealed 子类。
- 单测分层：core 纯 JVM 覆盖状态机/令牌桶/契约；Android Robolectric 覆盖 Worker 契约/通知清理；
  Compose 覆盖暂停态中英文与回调；真机 M4 验证暂停→杀进程→重开恢复进度与限速冒烟。
