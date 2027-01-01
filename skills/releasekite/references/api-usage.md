# 使用更新 API

目标：在已经接入的宿主 App 中正确使用 `UpdateManager`、状态机、通道与策略。
完整签名：[API 契约](https://github.com/IAmKings/ReleaseKite/blob/main/docs/API_CONTRACT.md)。

## 1. 状态机（决定 UI 该展示什么）

| `UpdatePhase` | UI | 是否可取消 |
|---|---|---|
| `Idle` / `Checking` / `UpToDate` | 无弹窗；设置行内联状态 | — |
| `Available`（普通） | 版本/大小/日期/说明 +「立即更新 / 稍后」 | ✅ |
| `Available`（强制） | 标题「需要更新」，无「稍后」 | ❌ |
| `RolloutPending` | 无弹窗；设置行显示“正在分批推送（N%）” | — |
| `Downloading` / `Verifying` | 进度/校验，无操作按钮 | ❌ |
| `DownloadFailed` | 可读失败原因 +「重试」；强制态受逃生阈值限制 | ✅（强制态受限） |
| `NeedInstallPermission` | 「去设置 / 取消」 | ✅ |

完整失败原因（`UpdateFailure`）与文案映射见 API 契约 §1.3 / Compose 测试；不要在宿主自绘 UI 里
把不同 failure 都显示成“网络错误”。

## 2. Manager 公共操作

```kotlin
val manager = ReleaseKite.manager

manager.onAppEntered()              // 冷启动每进程一次：检查/展示缓存/恢复待安装
manager.onAppResumed()              // 每次回前台：通知权限/安装权限返回后续装
manager.checkNow()                  // 手动检查（下载/校验/待安装权限期间会被忽略）
// 0.11.0 后台周期检查（在 Application 初始化后）：ReleaseKite.schedulePeriodicCheck(context, 360)
// 取消：ReleaseKite.cancelPeriodicCheck(context)
manager.startDownload()             // Available -> Downloading
manager.retry()                     // DownloadFailed -> 重新下载
manager.dismiss()                   // 可取消状态下关闭弹窗
manager.setAutoCheckEnabled(false)  // 设置页开关
manager.setChannel(UpdateChannel.BETA)
manager.resetRouteHealth()
manager.installDownloadedIfReady()  // 点击通知/回前台后续装
manager.openInstallPermissionSettings()

val state: StateFlow<UpdateUiState> = manager.state
```

约束：

- `onAppEntered()` 有每进程一次的原子守卫，重复调用安全；`onAppResumed()` 每个 Activity/窗口的
  `onResume` 调用；
- `checkNow()` 在 `Downloading`/`Verifying`/`NeedInstallPermission` 期间忽略，避免打断不可取消流程；
- `setChannel(BETA)` 在 `config.betaChannelEnabled=false` 时被忽略；通道真正变化才清缓存/重置节流；
- 所有状态变更都通过 `state` 流；宿主不要自己维护一份 `phase` 副本。

## 3. 通道、灰度与强制

### Beta

- **决定通道的是 GitHub Release 的 `prerelease` 标记**（tag 含 `-` 如 `v1.2.3-beta.1` 是发布模板自动加 `--prerelease` 的约定，客户端不会只凭文件名判断）；
- Stable 走 `releases/latest`，并防御性拒绝 `draft`/`prerelease` 返回（`NoRelease`）；
- Beta 请求 `releases?per_page=10`（只取第一页），过滤 draft 后按 SemVer 取最高版本（包含 prerelease；`1.2.3-beta.1 < 1.2.3-rc.1 < 1.2.3`），可收到更高的正式版；
- `betaChannelEnabled=false` 时 `setChannel(BETA)` 会被忽略；不要把 Beta 标成正式 Release，否则 stable 用户可能收到测试版。

### 灰度

- `-update.json` 的 `rolloutPercent` 为 0–100；
- 客户端用 `sha256(installId + "|" + versionName)` 的前 8 字节按大端拼 64-bit、清符号位后 `% 100` 得到 `cohort`，命中条件为 `rolloutPercent >= 100 || cohort < rolloutPercent`；
- `-update.json` 内容决定灰度；资产/文件名不决定灰度，缺失/拉取失败/非法时回退 100% 非强制；
- 未命中：不弹窗；手动检查显示 `RolloutPending`（“正在分批推送 N%”）；
- 可严格验收的边界是 **0% 和 100%**；中间比例是本地确定性抽样，无法从 UI 直接看到分桶值，也不上报遥测；强制更新优先于灰度。

### 强制

- `minSupportedVersion` 高于当前版本时进入强制态；
- 强制态不可取消、无「稍后」、绕过分桶与 dismissed；
- 连续下载失败达到 `config.forcedEscapeFailures`（默认 3）后允许“暂时退出”：计数为进程内累计；`networkPolicyBlocked`（计量网络策略拦截）不计入；单纯重试不归零，新的检查成功或进程重启才清零；
- 只对关键版本使用；演练后恢复 policy 并发布新版本，不要依赖客户端缓存过期。

## 4. 配置项语义（最常改的）

| 参数 | 关键语义 |
|---|---|
| `repository` | `owner/repo`，公开 GitHub Release 来源 |
| `apkAssetPattern` | 必须恰好命中一个 APK；建议收紧到 `.*-release-signed\.apk$` |
| `metadataAssetSuffix` | `"-update.json"` 启用灰度/强制；`null` 等价 100%/非强制 |
| `requireChecksum` | 默认 true；无 digest 且无 `.sha256` 时拒绝下载（`NoChecksum`） |
| `downloadMirrors` | 默认内置大陆公共代理（`ghfast.top` 等 3 个，直连失败按序回退）；`https://` 且 `/` 结尾；`emptyList()` 关闭 |
| `downloadSegments` | 可选单链接多分片并发数，`0..16`，默认 `1` 关闭（`0`=自适应：默认仅非计量网络，按文件大小/带宽估计选 1..8 片；`2..16`=固定）；Range 分段，每片 ≥256 KiB，分段落盘续传，不支持 Range 自动回退单流 |
| `autoCheckIntervalMs` | 成功检查后的节流；默认 24h |
| `autoRetryIntervalMs` | 自动检查失败后的退避；默认 1h |
| `cacheRevalidateIntervalMs` | 普通/灰度缓存重新校验；默认 6h |
| `forcedCacheMaxAgeMs` | 强制缓存过期后先联网校验；默认 24h |
| `downloadTimeoutMs` / `downloadStartTimeoutMs` | 下载整体超时 / WorkManager 启动看门狗 |
| `forcedEscapeFailures` | 强制下载连续失败多少次后允许暂时退出（重试不归零；新检查成功/进程重启归零；网络策略拦截不计） |

## 5. 宿主自绘 UI（不挂 Host）

必须自行补齐：

```kotlin
manager.onAppEntered()
manager.onAppResumed()
ReleaseKite.onForeground()
ReleaseKite.onBackground()

val state by manager.state.collectAsState()
ReleaseKiteUpdateDialog(
    state = state,
    actions = ReleaseKiteActions(
        onDownload = manager::startDownload,
        onDismiss = manager::dismiss,
        onRetry = manager::retry,
        onOpenInstallSettings = manager::openInstallPermissionSettings,
    ),
)
```

如果不确定，用 `ReleaseKiteHost()` + `ReleaseKiteUpdateRow(manager)`，不要手写状态机。

## 6. 安装/下载恢复语义

- 下载状态由 WorkManager 唯一任务驱动；进程重启后按 `workId` 恢复，`.part` 保留；
- 通知权限被拒不会导致下载失败；后台完成时 Host 回前台会自动续装；
- 取消系统安装后不会在下次启动自动重装（`consumedWorkId`/`installedVersion` 记录）；
- 强制更新的“暂时退出”只在本进程关闭当前强制弹窗；下次冷启动仍按强制缓存提示，直到服务端 policy 恢复或被新检查清除；
- 旧版本没有 target 绑定的任务会被取消并保留半包；不要手工删除 target prefs 来“修复”。
- 0.13.0 起默认通知栏提供「暂停」/「继续」Action（进度通知 4201 与暂停通知 4206）；内部 `DownloadControlReceiver` 已由库 manifest 声明为 `exported=false`，不要重复声明或导出。广播冷启动依赖宿主既有的 `Application.onCreate → ReleaseKite.initialize()`；未初始化时 Action 安全忽略并写日志。不要自己给该 receiver 发隐式广播或向 Intent 塞配置/token。
- 0.14.0 下载自动重试：默认对 `Network`/`Timeout`/HTTP 5xx/408/425/429/`rateLimited` 最多自动重试 2 次（退避 30s 起、5 分钟上限、指数 2×、±20% 抖动、限流 4×）；`ReleaseKiteConfig` 末尾可配 `downloadAutoRetryMaxRetries`（0..5，0 关闭）、`downloadAutoRetryBaseDelayMs`、`downloadAutoRetryMaxDelayMs`。中间失败不进入 `DownloadFailed`，最终失败只计一次强制失败；`Downloading.autoRetryNumber`/`nextRetryAtMillis` 表示等待重试，重启由 `UpdateStore` 的 `download_retry` 恢复。冷启动首个 `RUNNING` 前点击通知栏暂停会先缓冲并在真实进度到达后应用。

## 7. 何时升级/回退

- 修 bug/新增 API：发新的 patch/minor，保持同一签名证书；
- 灰度/强制策略变更：改 `release-policy.json` → 新 tag/新 Release，避免覆盖同名资产；
- 发现版本有问题：把 `rolloutPercent` 调 0 并发布新 policy，或删除 Release（客户端会
  `ReleaseUnavailable` 并清强制缓存），然后恢复 `releases/latest`；
- 不要用相同 tag 重新上传不同 APK。

## 8. 失败排查入口

状态/失败码与原因见 [troubleshooting.md](troubleshooting.md)；完整实现细节见
[API 契约](https://github.com/IAmKings/ReleaseKite/blob/main/docs/API_CONTRACT.md) 和
[安全模型](https://github.com/IAmKings/ReleaseKite/blob/main/docs/SECURITY.md)。



## 9. 后台周期检查（0.11.0，可选）

```kotlin
ReleaseKite.initialize(context, config)
ReleaseKite.schedulePeriodicCheck(context, intervalMinutes = 360, unmeteredOnly = true)
ReleaseKite.cancelPeriodicCheck(context)
```

- 最小间隔 15 分钟；默认仅非计量网络（Wi‑Fi/以太网）且电量不低；系统 Doze/省电策略可延后触发；必须已 `initialize`；
- 复用当前 `UpdateSource`/config/store（含 Gitea/Gitee 可选源与自定义源）；`autoCheckEnabled=false`、前台、下载/校验/待安装/暂停快照/待安装记录时跳过；
- 成功后台检查写缓存/节流（语义同前台检查）；强制更新优先于 dismissed/灰度，发现可提示新版本发通知（ID 4204，点击打开宿主、不带安装 extra）；灰度未命中/已取消不通知；
- 不打断下载/安装；应用仍在后台且非 busy 时同步可展示 UI phase（Available/UpToDate/RolloutPending/Idle）与缓存/lastCheckAt，使通知点击回到同一进程立即展示；不发 `UpdateEvent`；失败只记日志/尝试时间（普通失败保留缓存/phase；NoRelease 清缓存并回 Idle）；后台结果带 channel/taskId，切通道或启动前台/手动检查后旧结果丢弃且无副作用；dismiss/关闭自动检查/切通道/开始下载/Worker Skipped 清理更新可用通知。


## 10. 权限与诊断（0.11.1）

- 库 manifest 声明 `INTERNET`、`ACCESS_NETWORK_STATE`、`REQUEST_INSTALL_PACKAGES`、`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE`/`FOREGROUND_SERVICE_DATA_SYNC`；不申请存储权限（WorkManager 依赖通常再合并 `WAKE_LOCK`/`RECEIVE_BOOT_COMPLETED`）。
- 缺失权限不崩溃：通知静默跳过（下载/安装继续）；安装权限缺失进入 `NeedInstallPermission`；`ACCESS_NETWORK_STATE` 缺失按计量网络保守降级；FGS 失败降级无 FGS 下载；`INTERNET`/网络失败转为失败态。
- 统一查看 `ReleaseKite` 日志：`adb logcat -s ReleaseKite`；缺少 `POST_NOTIFICATIONS`、`REQUEST_INSTALL_PACKAGES`、`ACCESS_NETWORK_STATE`、`FOREGROUND_SERVICE`/`FOREGROUND_SERVICE_DATA_SYNC`、`INTERNET` 或通知关闭/发送失败均会输出含权限或原因的可定位警告。
- 完整权限表与更新策略摘要见 [README](https://github.com/IAmKings/ReleaseKite/blob/main/README.md)「权限清单与诊断」「更新策略与发布约定」。


## 11. Gitee 可选源（0.12.0）

```kotlin
val config = ReleaseKiteConfig(
    repository = "owner/repo",
    apkAssetPattern = Regex(""".*-release-signed\.apk$"""),
    metadataAssetSuffix = "-update.json",
    downloadHostAllowlist = setOf("gitee.com", "foruda.gitee.com"),
)
ReleaseKite.initialize(
    context = this,
    config = config,
    updateSource = GiteeUpdateSource(
        baseUrl = "https://gitee.com",
        config = config,
        tokenProvider = { null }, // 公开仓库可省略；私有仓库返回 access_token
        perPage = 20, // 1..100，仅取列表第一页
    ),
)
```

- **公开仓库无需 token**（实测匿名 API 限流约 60 次/小时）；私有仓库可选 `tokenProvider`，token 作为 query `access_token` 只发给 API 与同 host metadata，异常/空白/未提供按无 token，不落盘/日志/UpdateInfo，重定向不保留；私有资产下载仍需自定义 `downloadScheduler`。
- Stable 先请求 `releases/latest`；若返回 prerelease/draft（Gitee latest 可能返回 prerelease），回退 `releases?page=1&per_page=N&direction=desc` 取最高非预览 SemVer；Beta 从该 desc 列表过滤 draft 后取含 prerelease 最高 SemVer（按选中 Release `prerelease` 标 BETA/STABLE）。
- 附件走 `releases/{id}/attach_files?page=1&per_page=100`（仅第一页最多 100 个，源码 archive 不参与）；Gitee API 附件**无 digest**，回退同名 `.sha256` 附件，`requireChecksum=true` 且无校验值 → `NoChecksum`；`-update.json` 来自受信 host，失败回退 100%/非强制。
- 错误：404→`NoRelease`；403/429→`Http(code, rateLimited=true)`（Gitee 实测限额返回 403 且无 X-RateLimit 头）；超时/IO→`Timeout`/`Network`；坏 JSON/附件/全部 tag 不可解析→`Parse`；缺/多 APK→`IncompleteRelease`。无 ETag/304。
- Gitee 附件 URL 通常 `gitee.com` → 302 `foruda.gitee.com` 签名地址；内置下载 `downloadHostAllowlist` 必须同时包含两者。附件 CDN 当前不保证 Range（实测返回 200 全量），多分片/断点续传自动回退单流，不要依赖分段续传。
