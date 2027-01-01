# Changelog

本项目遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 的结构，
版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

## [Unreleased]

## [0.14.0] - 2027-01-01

### Added

- **跨任务下载自动重试**：`DownloadRetryPolicy` 对 `Network`、`Timeout`、HTTP 5xx/408/425/429/`rateLimited` 自动重试，对解析/校验/安装/下架等不可恢复错误不重试；退避采用指数倍率 2、±20% 抖动、限流 4× 与单次 `maxDelay` 截断。`ReleaseKiteConfig` 末尾新增 `downloadAutoRetryMaxRetries`（默认 2，范围 0..5，0 关闭）、`downloadAutoRetryBaseDelayMs`（默认 30_000ms，>=0）、`downloadAutoRetryMaxDelayMs`（默认 300_000ms，必须 >= 基础退避）。
- **重试持久化与跨进程恢复**：新增 `DownloadRetryState`；`UpdateStore.downloadRetryState()/saveDownloadRetryState()` 增加默认兼容方法，`InMemoryUpdateStore` 与 `SharedPrefsUpdateStore`（`releasekite_update` 单 key `download_retry`，schema=1，同步 commit）实现读写；损坏/非法 key 读取时返回 `null` 并清除。Manager 在 Init 校验通道/目标版本/配置/TTL/时钟容差/暂停与待安装冲突，按持久化的 `autoRetryNumber` 与剩余延迟恢复，并对齐已有 WorkInfo（WAITING/RUNNING 接管、FAILED 仅在持久化 `workId` 匹配当前槽位时结算、未绑定/无已有任务按剩余延迟重排）；先持久化再调度，旧代际、旧 workId 与重复 FAILED 不会重复推进预算。
- **Android 延迟调度与重试等待 UI**：`UpdateDownloadScheduler.enqueueDelayed` 提供兼容默认实现；`WorkManagerUpdateDownloadScheduler` 使用 `setInitialDelay` 持久化延迟（负延迟归零）、沿用唯一工作 `REPLACE`、绑定下载目标并按 workId/唯一工作取消。`UpdatePhase.Downloading` 末尾追加向后兼容可选字段 `autoRetryNumber`/`nextRetryAtMillis`，Compose 弹窗/设置行新增中英文等待重试文案并更新进度条无障碍描述。
- **冷启动立即暂停**：`UpdateManager.pendingPause` 在首个 `RUNNING` 到达前缓冲通知栏暂停，首个 `RUNNING` 到达后按真实进度执行暂停、取消 Work、保存 `PausedDownload` 并发出暂停通知；新下载/恢复/dismiss/切通道/终态会清除缓冲，不误暂停后续任务。

### Fixed

- 修复可恢复下载失败直接进入 `DownloadFailed` 的问题：中间自动重试失败不发送 `DownloadFailed` 事件、不增强制失败计数；重试耗尽或不可重试失败只计一次。手动 `retry()` 重置自动重试预算，但保留 `forcedEscapeFailures` 计数。
- 修复暂停/恢复、网络策略与自动重试的交互：重试等待态暂停/dismiss 清理 `download_retry` 并取消延迟 Work；活动重试暂停保存进度快照；继续/新下载从重试预算 1 开始；`UNMETERED_ONLY` 拦截不创建/续跑重试且不增强制失败计数；`NetworkPolicyBlocked` 保持既有失败提示。
- 修复通知栏冷启动立即点击「暂停」早于首个 WorkState 到达时静默丢失的问题；0.13.0 冷启动立即「继续」路径保持兼容。

### Tests

- 测试总量 **502 例**（core 266 / Android 92 / Compose 102 / Gitea 21 / Gitee 21），0 失败为门禁；新增 `DownloadRetryPolicyTest`、自动重试清理/状态机/交互/冷启动暂停的 core 回归、Android 延迟调度与 Receiver 冷启动暂停回归、Compose 中英文等待重试 UI/无障碍回归；完整门禁含 Debug/Release、lint、`publishToMavenLocal` 与 consumer R8 smoke。

## [0.13.0] - 2026-12-31

### Added

- 0.13.0 通知栏下载控制：进度通知增加「暂停」动作；暂停态由 Manager 发送独立暂停通知（ID 4206）并提供「继续」动作，通过 `exported=false` 的 `DownloadControlReceiver` 调用既有 pause/resume 状态机；`UpdateNotifier` 新增默认 no-op 的 `notifyDownloadPaused`/`cancelDownloadPaused` 回调，保持旧自定义 notifier 兼容。
- 0.13.0 Maven Central 发布接入：五模块支持 `-PMAVEN_CENTRAL_PUBLISH=true -PGROUP=io.github.iamkings` 的 sources/javadoc、GPG 签名与 nmcp 聚合部署；新增 `scripts/validate-maven-central-bundle.py` 与 `publish-maven-central.sh`、`.github/workflows/publish-maven-central.yml`；现有 JitPack/GitHub Packages 发布行为保持不变。

### Fixed

- 通知栏「继续」在进程冷启动时等待异步 `Init` 恢复暂停快照后再执行，避免首次点击静默失效；Init 未恢复出有效暂停快照时清理可能遗留的暂停通知。

### Changed

- 项目 group/version 统一由根 `GROUP`/`VERSION_NAME` 驱动，确保 Maven Central 分组下模块间 POM 依赖坐标一致。
- Android 通知 Action/Receiver 与冷启动恢复场景新增测试（总数 463）。

## [0.12.1] - 2026-12-30

### Fixed

- 0.12.0 二次审查修复：
  - Gitea/Gitee 可选源提取共享 core `ReleaseSourceSupport`（JSON 解析、单 APK/校验/元数据资产选择、`SafeHttpClient` 状态/错误读取、受信 metadata 合并），消除 Gitea/Gitee `GiteeUpdateSource`/`GiteaUpdateSource` 的大段重复实现；Gitea 错误映射保持 `rateLimited=429 || X-RateLimit-Remaining=0`，Gitee 保持 403/429 全部 `rateLimited=true`。
  - 修正 `docs/API_CONTRACT.md` §4 Gitea 错误映射被误改为 Gitee 口径的问题；修正 `skills/releasekite/references/api-usage.md` Gitee 403/429 说明；清理 ARCHITECTURE/skills/SafeHttpClient 中仅写 Gitea 的残留文案与 `Gitea 源按需额外添加`。
  - Gitee 测试补强：access_token URL 编码、同 host 重定向不转发 token query、允许的外部 metadata host 不带 token、`/api/v5` baseUrl 归一化；Gitee 测试 17→21，总数 456（core 233 / Android 82 / Compose 99 / Gitea 21 / Gitee 21）。

## [0.12.0] - 2026-12-30

### Added

- 新增独立纯 JVM 可选模块 `releasekite-source-gitee`：`GiteeUpdateSource` 基于 Gitee API v5，不进入默认依赖图。
  - Stable：`releases/latest`；若返回 prerelease/draft（Gitee 实测 latest 可能为 prerelease）则回退 `releases?page=1&per_page=N&direction=desc` 取最高非预览 SemVer；Beta：从 desc 列表过滤 draft 取含 prerelease 最高 SemVer（返回通道按选中 Release 的 `prerelease` 标记）；
  - 附件：`releases/{id}/attach_files?page=1&per_page=100`（仅第一页最多 100 个）；Gitee API 无 digest，未来可选 `digest` 优先、否则回退同名 `.sha256` 附件；`requireChecksum=true` 无校验值→`NoChecksum`；`-update.json` 合并/受信 host/失败回退；
  - 鉴权：公开仓库匿名；私有可选 `tokenProvider` 作为 query `access_token` 仅附加到 API 与同 host metadata，重定向不保留、不落盘/不日志/不进入 `UpdateInfo`，异常/空白/缺省按无 token；私有资产下载仍由宿主 `downloadScheduler`；
  - 传输与限制：复用 `SafeHttpClient`（重定向/HTTPS/host 白名单/取消断连）；404→`NoRelease`，403/429→`Http(rateLimited)`，超时/IO→`Timeout`/`Network`，坏 JSON/附件/全非法 tag→`Parse`；无 ETag/304；Gitee 附件 CDN 跳到 `foruda.gitee.com`、需 `downloadHostAllowlist` 包含 `gitee.com`+`foruda.gitee.com`，Range 返回 200 全量，下载器回退单流。
- 五模块构建/发布：JitPack 根 `install`、`gradle/publishing.gradle.kts`、GitHub Packages workflow、CI、consumer smoke、`test-publish-workflow.py` 与文档/示例（新增 `samples/gitee-source/README.md`）加入 `releasekite-source-gitee`；测试新增 17 例，总数 452（core 233 / Android 82 / Compose 99 / Gitea 21 / Gitee 17）。

## [0.11.1] - 2026-12-30

### Changed

- 精简 README：移除 0.5.0–0.11.0 历史更新正文（保留 0.11.1 最新摘要并链接 `CHANGELOG.md`/`ROADMAP.md`/GitHub Releases），新增「权限清单与诊断」与「更新策略与发布约定」（tag/资产命名、Beta `prerelease`、灰度分桶、强制与失败逃生阈值、缓存/节流/后台检查）。
- 同步 `INTEGRATION.md` §5.6 权限表与日志诊断、`SECURITY.md` 权限缺失降级边界、`RELEASE_PIPELINE.md` 命名与策略约束（修正强制失败计数说明：重试不归零，成功检查/进程重启才清零）、`TESTING.md`、docs site、skills 与 ROADMAP。

### Fixed

- 权限缺失安全降级与 `ReleaseKite` 警告日志（0.11.1）：缺少/拒绝 `POST_NOTIFICATIONS` 或系统通知关闭时通知静默跳过并提示权限名；缺少 `REQUEST_INSTALL_PACKAGES`/未开启“安装未知应用”时返回 `NeedInstallPermission`/`PermissionRequired` 并记录警告（不崩溃）；`ACCESS_NETWORK_STATE` 读取异常时按可联网、计量网络保守降级并记录警告；`FOREGROUND_SERVICE`/`FOREGROUND_SERVICE_DATA_SYNC` 或 FGS 启动失败降级无 FGS 下载并记录含权限名的警告；未分类检查/下载异常记录 `INTERNET` 诊断提示；通知渠道创建/发送失败也记录警告。
- 测试：Android 新增 3 例权限缺失降级/日志断言（通知、安装、网络状态），总数 435（core 233 / Android 82 / Compose 99 / Gitea 21）。

## [0.11.0] - 2026-12-30

### Added

- 后台周期检查（0.11.0）：`UpdateManager.checkForUpdateInBackground()` + `BackgroundCheckResult`；Android `ReleaseKite.schedulePeriodicCheck(context, intervalMinutes, unmeteredOnly = true)` / `cancelPeriodicCheck(context)`，WorkManager 唯一周期任务 `releasekite-periodic-check`（最小 15 分钟、默认仅非计量网络且电量不低）；`ReleaseKitePeriodicCheckWorker` 复用全局 manager/自定义源/store；发现可提示新版本发「发现新版本」通知（ID 4204，点击只打开宿主、不带安装 extra），无更新/灰度未命中/dismissed/NoRelease 取消提醒；强制优先、autoCheck 关闭/前台/下载·校验·待安装·暂停快照跳过；后台非 busy 时同步可展示 UI phase 与缓存（不发 `UpdateEvent`），不打断下载/安装；后台结果带 channel/taskId 代际校验，通道切换或前台/手动检查启动后丢弃旧结果且无副作用；dismiss/关闭自动检查/切换通道/前台检查完成/开始下载时清理更新可用通知，Worker `Skipped` 也取消旧提醒。
- 测试新增 25 例（core 后台检查 16 + Android 调度/Worker/通知 9），总数 432（core 233 / Android 79 / Compose 99 / Gitea 21）；新增 R8 keep/consumer smoke 校验与文档/skills 同步。

## [0.10.1] - 2026-12-30

### Fixed

- Gitea 可选源修复（0.10.1 审查）：`GiteaUpdateSource` 的 API/metadata 请求改为复用 core `SafeHttpClient` 与新增 `readBody`，统一重定向/HTTPS/host 白名单，并在连接、响应头与响应体阶段支持取消/超时立即断连；`tokenProvider` 抛异常、空白或未提供均按无 token 处理；Beta 列表非 draft 候选 `tag_name` 全部不可解析时改映射为 `Parse`（部分可解析仍取最高合法版本），与 API 契约/GitHub 源对齐。
- 测试基础设施将 `MockHttpsServer`/`TestTlsSupport` 迁至 `releasekite-core` `testFixtures`，供 Gitea 模块测试复用，移除跨模块测试源目录引用。
- 同步 `ARCHITECTURE`/`TESTING`/`INTEGRATION`/`API_CONTRACT`/`README`/docs site/`samples/gitea-source`/skills 与 CI 注释/步骤名中的四模块、Gitea 鉴权/通道与测试计数表述。

### Tests

- Gitea 测试由 6 例增至 21 例：新增 tokenProvider 异常/空白/未提供、Stable 拒绝 draft/prerelease、Beta 全部非法 tag→`Parse`、Beta 仅 draft→`NoRelease`、403/429/500 限流映射、坏 JSON/非法 tag、缺 APK、重定向越界 host、metadata host 拒绝/失败回退/外部 host 去 token、慢响应头/慢 body 取消断连；总测试数 407（core 217 / Android 70 / Compose 99 / Gitea 21）。
- 真实 Gitea 1.24.6 HTTPS 实例验证记录（公开仓库匿名、私有仓库 token/无 token、`.sha256` 回退、`-update.json` 合并、附件鉴权）见 `docs/TESTING.md` R-15；验证用自签证书/凭据未提交。

## [0.10.0] - 2026-12-30

### Added

- 新增可选纯 JVM 源模块 `releasekite-source-gitea`：`GiteaUpdateSource` 支持自托管 Gitea API v1 的
  `releases/latest`（Stable）与 `releases?limit=N`（Beta 最高 SemVer，过滤 draft）、`Authorization: token`
  可选鉴权（仅首跳、重定向剥离、不落盘/日志）、Attachment `digest`/`.sha256` 校验、可选 `-update.json`
  合并（受信任 host、失败回退默认策略）；不进入默认 `releasekite-core`，不增加默认依赖。
- 四模块发布/接入：JitPack 根 `install`、GitHub Packages workflow、CI、consumer smoke 与文档/示例均加入
  `releasekite-source-gitea`；新增 `samples/gitea-source/README.md`；测试总数 **392 例**
  （core 217 / Android 70 / Compose 99 / Gitea 6）。

## [0.9.1] - 2026-12-30

### Added

- 自定义/私有更新源接入示例与校验工具：新增 `samples/custom-source/`（公共/预签名源示例、
  `JsonUpdateSource.kt` 参考实现、私有鉴权源 `downloadScheduler` 可编译骨架与示例 manifest）与
  `scripts/validate-custom-source.py`（manifest/APK SHA-256/`update.json` 校验，带单元测试
  `scripts/test-custom-source-tool.py` 并接入 CI）；`skills/releasekite/references/integration.md`
  同步 0.9.0 自定义源能力。
- `docs/ROADMAP.md` 新增「后续候选评估项（0.9.0 之后）」，集中记录 Gitea/Gitee 可选源模块、Play
  In-App Updates、后台周期检查、自动重试、增量/多 ABI、Maven Central 等未实施项的优先级与决策状态。

### Fixed

- 0.9.0 审查修复：同步 `docs/SECURITY.md`/`docs/ARCHITECTURE.md`/`skills/releasekite/SKILL.md` 的 0.9.0 自定义源安全边界与默认 GitHub 定位；修正 `samples/custom-source` 的元数据说明、示例 `metaUrl`、`JsonUpdateSource` BETA 通道语义与坏 JSON 分类（Parse）；新增可编译的自定义鉴权调度器/Worker 骨架 `sample/.../CustomSourceAuthExample.kt`；收拢 host 白名单归一化与 `effectiveMirrorPrefixes` 去重；补充 Worker 计量网络预检/自定义 host 接线回归与下载器重定向拒绝/自定义模式禁用镜像测试（测试总数 386：core 217 / Android 70 / Compose 99）。

## [0.9.0] - 2026-12-29

### Added

- 0.9.0 自定义/私有下载源：`ReleaseKiteConfig.downloadHostAllowlist`（非空进入自定义源下载模式，仅允许显式列出的 HTTPS host、路径不限 GitHub release 布局、禁用内置 GitHub 镜像）；`HttpUpdateDownloader` 新增 `allowedDownloadHosts` 与 `requestHeadersProvider`（请求头仅每次尝试首跳发送、重定向剥离）；`DownloadRequest`/Worker 契约透传 `download_host_allowlist`；`ReleaseKite.initialize(..., downloadScheduler = ...)` 支持为私有鉴权源注入自定义调度器/Worker，无需手动装配 `UpdateManager`。
- 0.9.0 下载网络策略：`ReleaseKiteConfig.downloadNetworkPolicy`（`DownloadNetworkPolicy.ANY` 默认 / `UNMETERED_ONLY`）、`DownloadRequest.networkPolicy`、Worker input `network_policy`；Worker 在计量网络预检拦截且不启动 FGS/不写下载字节；`UpdatePhase.DownloadFailed.networkPolicyBlocked` 与 `DownloadWorkState.networkPolicyBlocked` 透传（不新增 sealed 子类、不计强制失败逃生次数）；Compose 弹窗/设置行补齐中英文 Wi‑Fi 提示。
- 自动化测试增至 382 例（core 215 / Android 68 / Compose 99），覆盖自定义 host/header/重定向剥离、网络策略契约与 facade 注入；`TESTING.md` 增加 R-13/R-14 真机项；README/API_CONTRACT/ARCHITECTURE/INTEGRATION/文档站/skills 同步。

## [0.8.2] - 2026-12-29

### Fixed

- 0.8.1 二次复审修复：`SharedPrefsUpdateStore` 暂停快照兼容读取 0.8.0 扁平格式与 0.8.1+ 嵌套 `info`
  格式并保留 `pausedAtMillis` 往返；恢复 `PausedDownload.pausedAtMillis` 末尾默认参数以保持 0.8.0
  公开 API/构造器兼容；`UpdateInfoJsonCodec` 改为 `JsonObject` 进出并同时驱动 `cached_*` 缓存字段与
  `paused_download` 编解码；`cleanupOldDownloadCache` 只读 Manager 暂停快照且构造期同步种子化；
  `SECURITY.md`/`INTEGRATION.md` 补齐 `paused_download` 与 7 天清理说明；统一
  README/ROADMAP/INTEGRATION/ReleaseKiteConfig 的限速口径并修正 0.8.0 M4 记录矛盾；新增两条暂停快照
  迁移回归测试（371 例：core 210 / Android 66 / Compose 95）。

## [0.8.1] - 2026-12-29

### Fixed

- 0.8.0 复审修复：`cleanupOldDownloadCache` 跳过暂停快照对应版本，避免暂停超过 7 天后分片被删但快照仍恢复
  导致从 0 重下；暂停态设置行展示已下载/总大小（`Download paused · N% · downloaded / total`）；
  0.8.1 曾移除 `PausedDownload.pausedAtMillis`（二次复审发现破坏 0.8.0 公开 API 兼容，已在 0.8.2 恢复）；`UpdateManager` 抽取 `abortActiveDownload` 与暂停相位归一化 helper；暂停快照 `UpdateInfo`
  JSON 编解码收敛到 `UpdateInfoJsonCodec`（0.8.2 扩展到 `cached_*` 字段）；补充虚拟时钟下
  1/2/4 分片端到端合计吞吐测试与暂停文件保留测试；修正真机限速记录口径（3s 窗口采样含突发/开销，
  不能作为上限证明），`SECURITY.md` 补 `paused_download` 持久化说明（`INTEGRATION.md` 与 7 天清理说明
  在 0.8.2 补齐）。

## [0.8.0] - 2026-12-29

### Added

- 0.8.0 M3 Compose 下载控制：`ReleaseKiteActions` 末尾新增可选 `onPause`/`onResume`（默认 no-op，
  旧位置构造兼容）；`ReleaseKiteHost` 接线 `manager.pauseDownload()/resumeDownload()`；下载弹窗新增
  暂停按钮、暂停态标题/提示/继续下载按钮（不可通过返回键/点外部关闭）；设置行暂停态显示进度百分比；
  中英文资源与可访问性文案同步（`releasekite_update_pause`/`releasekite_update_resume` testTag）。
- 0.8.0 M2 全局限速：`ReleaseKiteConfig.downloadMaxBytesPerSecond`（默认 0 不限速、负数构造拒绝）；
  `DownloadRequest.maxBytesPerSecond` 与 Worker input `max_bytes_per_second`（缺省/负值回退 0）透传；
  core `TokenBucketRateLimiter`（1 秒容量突发、单调时钟、可取消 `delay` 等待）通过 `TransferThrottle`
  在单次 `download()` 的单流、线路重试与多分片间共享，APK 响应体数据合计受上限约束；0 值不创建限速器。
- 0.8.0 M1 下载暂停/恢复：`UpdatePhase.Downloading` 末尾新增 `paused: Boolean = false`；
  `UpdateManager.pauseDownload()`/`resumeDownload()` 支持暂停保留 `.part`/分片进度、跨进程恢复暂停快照
  与重新入队续传；`UpdateStore` 新增带默认实现的 `pausedDownload()`/`savePausedDownload()`；
  `PausedDownload` 持久化目标版本与进度；`claimWorkEvent` 隔离迟到旧 Work。Worker 取消路径清理进度通知。

## [0.7.2] - 2026-12-29

### Fixed

- 0.7.0/0.7.1 复审修复：`DownloadCompleted` 改为经 `dispatch`/`Effects` 发送，事件与状态迁移顺序一致；
  `InstallResultReceiver` / `PackageReplacedReceiver` 通过 `goAsync()` 在后台线程落盘并捕获异常，
  避免主线程同步 `commit()` 与持久化失败崩溃；`PackageReplacedReceiver` 仅在存在 ReleaseKite
  安装标记时记录 `SUCCESS`，不把 Play 商店等外部更新误报为安装结果。
- 同步 `InstallResult.Failed` 现在也会发出 `InstallFinished(FAILED)`；`dismiss()` 清理
  `InstallNotCompleted` 时同步清理待安装记录；`UpdateFormat.formatEta` 与 Compose
  `installReasonCopy` 去重共享逻辑。
- 新增 facade 自定义安装器注入/默认 `installMode` 装配、PackageInstaller 会话提交、接收器后台落盘
  与外部更新忽略回归测试；三模块共 342 例。

## [0.7.1] - 2026-12-29

### Fixed

- 安装结果消费幂等：冷启动时 `onAppEntered` 与 `onAppResumed` 先后消费同一保留结果时不再重复发出
  `InstallFinished`；`InstallNotCompleted` 再次回前台会重新尝试消费，使后续到达的细分结果可覆盖早期
  `UNKNOWN` 原因；旧路径 `UNKNOWN` 判定同样幂等。
- 真机验证（Android 14 / API 34，23078PND5G）：`PACKAGE_INSTALLER` 会话完成 v1→v2 覆盖安装并回传
  `INSTALL_SUCCEEDED`，真实取消回传 `INSTALL_FAILED_ABORTED`；成功/取消结果均由 Manager 消费并只发一次
  `InstallFinished`，Compose 显示对应中文文案；拦截/失败分类通过接收器状态注入验证。新增 1 例冷启动
  幂等回归测试，三模块共 337 例。

## [0.7.0] - 2026-12-29

### Added

- **安装结果细分**：新增 `InstallOutcomeKind`（`SUCCESS`/`CANCELLED`/`BLOCKED`/`FAILED`/`UNKNOWN`）
  与 `InstallOutcome`；`UpdatePhase.InstallNotCompleted` 追加 `reason`/`detail`（默认 `UNKNOWN`，旧构造兼容）；
  Compose 弹窗与设置行按取消、Play Protect/系统拦截、失败、未知展示中英文文案，并展示系统诊断 `detail`。
- **平台安装路径**：`ReleaseKiteConfig.installMode` 新增 `UpdateInstallMode.PACKAGE_INSTALLER`
  （默认 `LEGACY_INTENT` 不变）；通过 `PackageInstaller` 会话写入/提交 APK，`InstallResultReceiver`
  映射成功/用户取消/系统拦截/失败，`STATUS_PENDING_USER_ACTION` 拉起系统确认；`PackageReplacedReceiver`
  监听 `MY_PACKAGE_REPLACED` 记录成功；结果持久化在 `releasekite_update`，由 Manager 在冷启动/回前台消费。
- **宿主可观测事件**：`UpdateManager.events: SharedFlow<UpdateEvent>`（best-effort，不阻塞状态机），
  覆盖 `CheckCompleted`、`DownloadStarted`、`DownloadCompleted`、`DownloadFailed`、`InstallStarted`、
  `InstallFinished`。
- **生态与自定义安装器**：`ReleaseKite.initialize(..., installer = ...)` 支持注入自定义 `UpdateInstaller`；
  `UpdateInstaller.install(apk, versionName)` 可选重载默认回退旧方法；`UpdateStore` 新增
  `pendingInstallOutcome()/savePendingInstallOutcome()` 默认实现，旧自定义 Store 无需改动；
  `INTEGRATION.md` 增加 PackageInstaller 路径、事件订阅、Play In-App Updates 与移除
  `REQUEST_INSTALL_PACKAGES` 权限变体的指南。

## [0.6.1] - 2026-12-29

### Added

- 通知栏下载进度新增速度/ETA 展示：`AndroidUpdateNotifier.progressNotification()/notifyProgress()`
  追加可选 `bytesPerSecond`/`etaSeconds` 参数（默认 0/-1，兼容旧调用）；未知 ETA 只显示速度，
  无速度样本保持原有版本+百分比文案；中英文资源同步。
- Compose 设置行下载态展示速度与 ETA（无 ETA 只显示速度）；下载弹窗在尚无速度样本时显示
  「正在准备下载…」，校验态新增完整性与签名校验说明；同步中英文资源与 UI 断言。

## [0.6.0] - 2026-12-29

### Added

- 0.6.0 M1 下载观测：`UpdatePhase.Downloading` 与 `DownloadWorkState` 新增 `bytesPerSecond`/`etaSeconds`
  （默认 0 / -1，旧构造兼容）；Worker 用单调时钟 1s 采样并写入 `bytes_per_second`/`eta_seconds`；
  Manager 透传；Compose 弹窗展示下载速度与 ETA（未知 ETA 仅显示速度）。
- 0.6.0 M2 自适应分片：`downloadSegments = 0` 启用自适应（1=关闭、2..16=固定，显式固定优先）；
  `adaptiveSegmentsUnmeteredOnly` 默认 true（仅非计量网络自动分片，计量网络回退单流）；按文件大小
  1MiB 起步分档（2..8 片）并结合 Android `linkDownstreamBandwidthKbps` 估计（慢网收缩到 2/4 片）。
  Worker 传入 `isUnmeteredNetwork` 与带宽估计，`DownloadRequest.segments`/Worker input 支持 0。

### Fixed

- 0.6.0 M1/M2 复审修复：`adaptiveSegmentsUnmeteredOnly` 经 `DownloadRequest` 与 Worker input
  `adaptive_segments_unmetered_only`（默认 true）透传，修复 Android 路径忽略宿主开关的问题；
  `ReleaseKiteConfig`/`DownloadWorkState` 新字段移至构造器末尾，保持旧位置参数调用源码兼容。
- Worker 网络探测合并为任务开始时一次快照（互联网/非计量/下行带宽估计一致），下载中途切换网络
  不会重新规划分片（下次任务生效）；契约非法段数（负数等）安全回退 1 而非误开自适应。
- D3 回归补齐：自适应分片每段重试上限 2，重试耗尽后线路连续失败计数与 6h 冷却；`formatSpeed`/
  `formatEta` 实际用于 Compose 弹窗并补中英文 UI 断言；Worker 速度采样以首个进度为基线，续传旧字节
  不再虚增首秒速度。

## [0.5.2] - 2026-12-29

### Fixed

- 0.5.1 复审修复：`UpdateDeliveryGuard` 使用强类型 `DeliveryToken`，待安装恢复流程（`PrepareInstallPending`）
  也签发/校验 token，旧通道的校验/安装结果不再清 pending 或覆盖新状态。
- `launchInstaller` 启动前与返回后均复验 token，旧交付不再调用安装器、写入 `markInstallerLaunched`
  或派发旧安装器结果；`markDelivered` 统一经 `dispatch(ClaimDownloadDelivery)` 单入口执行。
- 文档补齐 `UpdateDeliveryGuard.kt` 文件职责与 recheck 说明。

## [0.5.1] - 2026-12-29

### Added

- 下载成功结果交付守卫 `UpdateDeliveryGuard`（参考 Sonlet `SessionGenerationGuard`）：
  失败/取消/被替换的 `workId` 进入有界退休表，其迟到 `SUCCEEDED/RUNNING` 不再进入校验/安装；
  `SUCCEEDED` 接受后签发 delivery token，切通道/新下载/失败会关闭窗口，迟到校验结果不写 pending/不启动安装器。
- `UpdateDeliveryGuard` 支持 `markDelivered` 单次交付与 `confirmDelivery` 确认关窗，补纯 JVM 单测。

### Fixed

- 修复下载失败后同一 `workId` 的迟到 `SUCCEEDED` 可能被当作历史成功而重新安装的问题。
- 修复校验进行中切换更新通道后，旧校验结果仍可能写入待安装记录/拉起安装器的问题。

## [0.5.0] - 2026-12-29

### Added

- 下载层架构拆分（内部实现，公开 API 不变）：新增 `SafeHttpClient` 统一下载器、GitHub API 与
  `-update.json` 元数据的重定向（≤5 跳）、逐跳 HTTPS + host 白名单、Range 头与镜像校验；
  下载器拆出 `SegmentStore`、`PartVerifier`、`SegmentDownloader` 与 `RouteAttempt`。
- 取消/整体超时时主动 `disconnect` 在途连接（单流、分片与 `.sha256` 获取）；`SafeHttpClient`
  每一跳的 `responseCode` 也纳入取消监听，建连、重定向与等待响应头阶段的取消同样立即断连；
  API/元数据响应体读取每块检查取消并在 catch 中 `ensureActive()`，不会把取消吞成 `Network`/
  元数据默认值。取消仍原样上抛且不记为线路失败。
- `UpdateManager` 状态机串行化（单入口 reducer）：所有 UI 状态/代际/看门狗/安装标记迁移经
  `dispatch(Event)` 进入 `reduce`；store 读取（含 `installId` 生成、`routeHealth` 解析）在状态锁外
  的 `StoreSnapshot` 中完成，`reduce` 只做状态迁移并收集 `Effects`，释放状态锁后按事件顺序执行
  store 写/通知/调度器取消/日志/文件清理等副作用。网络、校验、安装等挂起副作用在锁外执行并以结果
  事件回送，删除散落的 `@Synchronized` 方法。
- 更新源扩展：`ReleaseKite.initialize(context, config, updateSource = ..., releasesApiBase = ...)`
  支持宿主注入自定义 `UpdateSource` 或覆盖 GitHub API base（默认仍为匿名
  `api.github.com`）；`GitHubUpdateSource` 支持 `If-None-Match`/304 条件请求并复用 Release 缓存；304 后仍重新拉取并应用 `-update.json`，保持 0.4.0 的灰度/强制元数据即时生效语义，元数据失败时回退默认 100%/非强制；`If-None-Match` 仅在初始 API 请求携带，不随重定向发送到其它 host；ETag 仅在 Manager 接受新缓存（cachedInfo 与响应 info 一致）后提交，避免检查被取消/取代时出现新 ETag 配旧缓存。
  `UpdateStore` 新增带默认实现的 `cachedEtag(channel)` / `saveCachedEtag(channel, etag)`，
  不破坏既有自定义存储；`SharedPrefsUpdateStore`/`InMemoryUpdateStore` 按通道持久化。

### Fixed

- `downloadSegments>1` 时若服务端对 Range 请求返回 `416`，或 `206` 响应缺少/携带非法
  `Content-Range`，现在清理分段状态并回退无 Range 单流下载（仍由整包大小 + SHA-256 校验兜底）。

## [0.4.0] - 2026-12-28

### Fixed

- 取消语义：`GitHubUpdateSource.fetchLatest`、下载入队与 `AndroidUpdateInstaller.install` 不再用
  `catch (Exception)` 吞掉 `CancellationException`，取消会原样传播而不是被误报为 `Parse`/`Network`。
- WorkManager 状态流只映射当前绑定的 `workId` 对应的 `WorkInfo`，被 `ExistingWorkPolicy.REPLACE`
  替换的旧任务（旧 `CANCELLED`/`SUCCEEDED`）不会覆盖当前下载状态；移除 Worker 永不触发的无效
  `setBackoffCriteria` 配置。
- `downloadSegments` 多分片下载：
  - 进度回调在下载器与 Worker 两层单调化，回退单流/重试不再让 UI 进度倒退；
  - 分段 `plan` 绑定总长、分片数、版本/tag、资产路径与 SHA-256，资产身份变化时自动丢弃旧分片；
  - 单段 `Network`/`Timeout` 有限重试 2 次后才交给线路回退；
  - 分片写入/目录初始化/组装 `IOException` 分别归类为 `FileUnavailable`，单流与分段空间预检按
    实际峰值区分（单流 1× + 50MB，分段 2× + 50MB）；单流模式或关闭分段时清理残留 `.segments` 目录。
- `startDownload` 成对清理 `installerLaunchedVersion` 与 `installerLaunchedVersionCode`；
  `SharedPrefsUpdateStore` 的安装/下载关键标记（`installerLaunchedVersion*`、`downloadedVersion/Path`）
  改用 `commit()` 同步落盘，且失败不再被静默忽略；标记清理走 `apply()`，避免主线程同步磁盘写入；
  `UpdateStore.markInstallerLaunched` 默认方法合并两枚安装器标记为一次 `commit`。
- 分段下载分片文件 `close()` 失败也归类为 `FileUnavailable`；C3 将锁范围扩到 `onWorkState`、
  安装/校验状态迁移与 `installPendingIfAnyLocked`（磁盘 I/O 与校验在锁外），补并发 `startDownload`
  回归测试。
- `UpdateManager` 关键状态迁移（`startDownload`、`claimWorkEvent`、`failDownload`、`dismiss`、
  `retry`、安装结果判定/同步、安装器结果落库）加 `@Synchronized`/同步块做最小串行化；
  不跨挂起点持锁，完整 reducer/串行队列重构留到 0.5.0。
- `downloadMirrors` 构造期校验 URL host 非空，拒绝 `https:///` 这类畸形前缀。
- 文档：`SECURITY.md` 补充默认第三方镜像的信任链说明（无 API digest 时 `.sha256` 也可来自镜像，
  最终兜底是安装前签名校验）与隐私提示；`INTEGRATION.md` 说明默认镜像的取舍与关闭方式。

### Added

- 单链接多分片并行下载（可选）：`ReleaseKiteConfig.downloadSegments`（默认 `1` 关闭，范围
  `1..16`）。同一线路内按 HTTP Range 将 APK 切成多段并发下载，每片至少 256 KiB；分段进度
  存放在 `.part.segments` 目录（`segment-<i>` 文件长度即已下载进度），支持失败重试/跨进程
  断点续传；全部分片完成后重组为 `.part` 并做整文件 SHA-256 与大小校验。服务器忽略 Range
  返回 200 或文件过小时自动回退现有单流。`DownloadRequest` 新增 `segments`，Worker 输入
  契约新增 `segments` 键。分片 `plan` 绑定资产身份（版本/tag/路径/SHA），单段 `Network`/`Timeout`
  有 2 次有限重试；进度回调单调递增；单段 IO 失败归类为 `FileUnavailable`。

## [0.3.0] - 2026-12-07

### Added

- 安装结果可观测：`UpdatePhase.InstallNotCompleted` + `UpdateStore.installerLaunchedVersionCode`。
  `InstallResult.Launched` 只代表安装器 Intent 已发出，正常安装/用户取消/被 Play Protect 拦截
  在库侧原本无法区分；现在拉起安装器时记录 versionCode，应用回前台或冷启动时与
  `environment.currentVersionCode` 比对，未变化即发布 `InstallNotCompleted`，变化则清理标记
  并记一次成功。弹窗与设置行提供中英双语文案，引导用户在系统安装页选择「仍要安装 /
  继续安装」而不是「扫描应用」（#3）。
- 兼容性提示：自定义 `UpdateStore` 实现需补上 `installerLaunchedVersionCode` 字段（编译期
  提示），`InMemoryUpdateStore`/`SharedPrefsUpdateStore` 已内置。

## [0.2.1] - 2026-12-05

### Fixed

- `state.routeHealth` 不再只反映冷启动快照：下载失败（含强制更新失败、已下架失败）与下载成功
  进入校验时都会从 store 重新同步线路健康，设置面板能看到 Worker 写回的最新冷却/失败计数
  （#1）。
- 下载整体超时（`withTimeout` 取消）现在也计入线路健康：逐线路捕获
  `TimeoutCancellationException` 并按一次 Timeout 失败记账后原样上抛，连续失败会正常累计、
  到达阈值触发 6h 冷却，镜像不再永远排在冷却线路后面（#2）。

## [0.2.0] - 2026-12-03

### Changed

- **行为变更**：`ReleaseKiteConfig.downloadMirrors` 默认值由 `emptyList()` 改为
  `UpdateDefaults.DEFAULT_DOWNLOAD_MIRRORS`（`ghfast.top` / `gh-proxy.com` / `ghproxy.net`，
  按序回退），用于大陆网络直连 GitHub Release 资产超时的场景。直连未冷却时仍优先
  直连，镜像只作回退；只影响资产下载，版本检查仍直连 `api.github.com`。传 `emptyList()` 可恢复
  旧行为（仅直连）。

### Added

- `skills/releasekite/`：AI agent skill，按“接入 / 使用 / 发布 / 维护 / 排障”路由到
  canonical docs，包含硬约束、最小事实和验证清单；标准 `skills/<name>/SKILL.md` 布局，
  支持 `npx skills add IAmKings/ReleaseKite --skill releasekite`；
- `scripts/install-skills.sh`：把 canonical skill 安装到 `~/.agents/skills` /
  `~/.claude/skills`（symlink 或 copy）；
- `scripts/test-skills.py` + CI 校验：frontmatter、必备章节、相对链接、secrets/本机路径；
- `AGENTS.md`：仓库内 agent 的 skill 入口指针；README 文档表增加 skills 链接；
- GitHub Pages 文档站：MkDocs Material 首页 + 现有 docs/API 渲染 + GitHub Actions Pages 部署。
- README 重构为更短的产品首页：项目定位、能力摘要、5 分钟接入、模块/发布/文档入口；
  详细配置、状态机、FAQ 继续指向 docs。

## [0.1.0] - 2026-10-30

首个公开版本：从 [ZhiBox](https://github.com/IAmKings/ZhiBox) 抽取的应用内更新库，
行为对齐 ZhiBox v0.1.17 的更新服务（含两轮第三方审查修复）。

### Added

- `releasekite-core`（纯 JVM）：
  - 语义化版本解析/比较（含预发布排序）、`UpdateInfo`/`UpdateFailure`/`UpdatePhase`/
    `UpdateUiState` 模型；
  - GitHub Release 解析（stable/beta）、markdown→纯文本说明（4000 字符上限）、
    `.sha256` 解析；
  - `ReleaseKiteConfig` 全量配置校验（仓库格式、镜像前缀、资产正则、超时/间隔等）；
  - `GitHubUpdateSource`：匿名 GitHub API、响应体上限、404/403(限流)/5xx 分类、
    `-update.json` 拉取（cache-buster + 手动重定向 + 逐跳 host 校验 + 镜像回退 + 坏 JSON 换路）；
  - `HttpUpdateDownloader`：HTTPS + 逐跳 host 白名单、镜像回退、`.part` 跨线路续传、
    流式 SHA-256、磁盘预检、原子落盘；
  - 节流/缓存策略（24h 成功、1h 失败退避、6h 缓存重校验、强制缓存 24h）、
    灰度分桶、强制更新判定、线路健康与冷却；
  - `UpdateManager` 状态机：检查代际、下载代际/WorkRequest 归属、20s 启动看门狗、
    成功去重、冷启动状态保护、后台完成通知与回前台续装、ReleaseUnavailable 处理。
- `releasekite`（Android 适配）：`ReleaseKite.initialize` 门面、WorkManager 后台下载
  Worker/调度器、SharedPreferences 存储、通知（渠道/进度/完成）、FileProvider、
  APK 包名/versionCode/签名校验、系统安装器与未知来源权限引导、前后台跟踪。
- `releasekite-compose`：`ReleaseKiteHost`、无状态 `ReleaseKiteUpdateDialog`、
  `ReleaseKiteUpdateRow`、`ReleaseKiteSettingsSection`；中英双语资源与 testTag；
  Material3 样式可配置（`ReleaseKiteDialogStyle`）。
- `sample`：可运行示例（真实 GitHub 仓库检查 + fake 状态 UI 走查）。
- 文档：`docs/ARCHITECTURE.md`、`docs/INTEGRATION.md`、`docs/RELEASE_PIPELINE.md`、
  `docs/SECURITY.md`、`docs/MIGRATION_ZHIBOX.md`、`docs/TESTING.md`、`docs/API_CONTRACT.md`。
- 发布模板：`.github/workflows/ci.yml`、`samples/github-workflows/release.yml`、
  `samples/release-policy.json`、`jitpack.yml`。

### Security

- 仅 HTTPS；重定向逐跳校验 host 白名单（github.com / objects.githubusercontent.com /
  release-assets.githubusercontent.com）；
- SHA-256 完整性校验（API digest 优先，`.sha256` 资产回退，`requireChecksum` 默认开启）；
- 安装前校验包名、`versionCode` 严格递增、签名证书集合与已安装应用一致；
- 不支持静默安装；始终经系统安装器与用户授权；
- 无遥测、无 token、匿名 API（60 次/小时/IP 限额，不绕过）。

### Fixed（发布前深度审查）

- 失败原因 wire code 改为固定字符串，不再依赖 R8 可能改名的 `failure::class.simpleName`；
- `NoRelease` 撤回强制缓存（新鲜缓存后台复查 + 过期缓存检查两条路径），避免已删除 Release
  的强制提示死循环；
- 下载恢复使用独立 `releasekite_download_target` prefs 按 `workId` 绑定完整 `UpdateInfo`，
  不再把刷新后的检查缓存误当成旧任务身份；旧的、无绑定目标的任务会取消并保留 `.part`；
- `verifyCachedForced` 的 `NoRelease` 分支增加 phase 守卫，下载/校验/待安装期间不再清缓存/覆盖状态；
- 下载状态流增加异常重连，`observe()` 取消操作移出 `Flow.map` 的 await 路径，避免管道静默死亡；
- Android 12+ 后台 FGS 启动受限时降级为无前台服务下载，不再把通知失败误报成网络失败；
- 前后台跟踪改为引用计数，修复多 Activity 重叠时误判后台导致不自动拉起安装器；
- APK 签名校验在 API 28+ `signingInfo==null` 时回退 deprecated `signatures`；
- `checkNow` 在下载/校验/待安装权限期间忽略，更新行同步置灰；
- `releasekite-compose` 以 `api` 暴露 Compose BOM/ui/ui-graphics，修复独立 consumer 编译失败；
- 下载任务 `onRequestId` 回调先做代际校验再持久化 target/提交任务，过期任务不覆盖新目标、不执行 REPLACE；
- `ReleaseKiteHost` 对前台引用做配对归还，多窗口重挂/销毁不会累计或误减引用计数；
- 发布策略 `minSupportedVersion: null` 归一化为缺省值，非法类型由 Python 回归 + CI 拒绝；
- 发布模板支持 `EXPECTED_CERT_SHA256` 强校验签名连续性；R8 使用 9.1.29 classpath 覆盖，
  消除 Kotlin 2.4 metadata 解析警告；
- sample 补 launcher icon/dataExtractionRules；Android 17 移动网络真机覆盖检查/下载/后台/
  force-stop 续传/安全拦截/同签名安装（设备矩阵见 `docs/ACCEPTANCE_2026-10-30.md`）；
- sample release 开启 R8/minify + resource shrink，新增独立 consumer smoke 与 CI release 门禁；
- 文档/测试矩阵同步为 230 例（core 119 / Android 36 / Compose 75 = 94 迁移 + 136 新增）。

### Known limitations

- 不支持增量更新（APK 签名约束）；
- 只支持公开 GitHub 仓库、单个 APK 资产；
- 完全离线时强制更新只能失败 3 次后暂时退出；
- 灰度比例是本地确定性分桶，覆盖比例以 0%/100% 边界与抽样验收为准。
