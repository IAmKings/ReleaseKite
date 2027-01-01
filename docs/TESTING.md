# 测试与验收

> 自动化矩阵 + 门禁命令 + 真机验收清单。自动化测试是回归的硬门禁；真机清单用于发布前
> 验证无法在 JVM/Robolectric 中覆盖的链路（系统安装器、WorkManager 跨进程、通知权限、
> 镜像网络、OEM 安装器）。

## 1. 测试分层

| 层 | 位置 | 技术 | 覆盖 |
|---|---|---|---|
| 纯 JVM 领域层 | `releasekite-core/src/test` | JUnit4 + `kotlinx-coroutines-test` + core `testFixtures` 中的自签 Mock HTTPS（`releasekite-core/src/testFixtures/kotlin/io/github/releasekite/core/testing/TestTlsSupport.kt`） | 版本/解析/策略/灰度/线路/下载/状态机/代际/看门狗 |
| 可选 Gitea 源 | `releasekite-source-gitea/src/test` | JUnit4 + `kotlinx-coroutines-test` + core `testFixtures` Mock HTTPS | Gitea API stable/beta、SemVer/draft/prerelease、token 首跳/重定向剥离、digest/`.sha256`、metadata 合并/回退、限流/Parse/超限/取消断连 |
| 可选 Gitee 源 | `releasekite-source-gitee/src/test` | JUnit4 + `kotlinx-coroutines-test` + core `testFixtures` Mock HTTPS | Gitee API v5 latest prerelease→列表回退、Beta desc 最高 SemVer、attach_files、无 digest→`.sha256`、access_token query、metadata 合并/回退、限流/Parse/取消断连 |
| Android 适配层 | `releasekite/src/test` | Robolectric + WorkManager test + `kotlinx-coroutines-test` | SharedPreferences 持久化、Worker 数据契约、调度器、门面初始化 |
| Compose UI | `releasekite-compose/src/test` | Robolectric + `createComposeRule` | 弹窗各 phase/按钮/取消规则/testTag、设置行、设置区、中英文案、格式化 |
| 真机 | 宿主应用（或接入发布链路的 sample） | 人工 | 系统安装器、未知来源权限、通知、弱网/镜像、跨进程续传、OEM 差异 |

## 2. 自动化矩阵（当前 502 个用例 = 94 个迁移 + 408 个新增）

### 2.1 迁移用例（94，逐条对应 ZhiBox 行为，详见 [`MIGRATION_ZHIBOX.md`](MIGRATION_ZHIBOX.md)）

> 运行方式分布：**82 个纯 JVM**（`:releasekite-core`）+ **2 个 Robolectric**（`:releasekite` `SharedPrefsUpdateStoreTest`）+ **10 个 Robolectric/Compose**（`:releasekite-compose` `ReleaseKiteUpdateDialogTest`）。

| 测试类 | 数量 | 覆盖 |
|---|---|---|
| `:releasekite-core` `AppUpdateManagerTest` | 33 | 状态机：节流、手动检查代际、下载成功/失败、安装、dismiss、强制/灰度、历史 FAILED、成功去重、看门狗、迟到入队 |
| `:releasekite-core` `UpdateApiAndDownloaderTest` | 14 | API 200/404/403 限流、元数据直连/重定向/镜像/坏 JSON、下载镜像回退、SHA 不符、无 checksum、Content-Range、URL 安全负向 |
| `:releasekite-core` `UpdateModelsTest` | 23 | 版本解析/预发布排序、Release 解析（digest/.sha256/缺资产/多资产）、markdown 清洗、启动策略 |
| `:releasekite-core` `UpdateRolloutTest` | 6 | 分桶确定性/边界、灰度资格、强制判定、元数据 schema 校验 |
| `:releasekite-core` `UpdateRoutesTest` | 6 | 直连优先/冷却、镜像排序、失败冷却、成功清零 |
| `:releasekite` `SharedPrefsUpdateStoreTest` | 2 | 缓存元数据 save→read 往返、旧缓存无 schema 标记未知、target prefs 独立绑定/恢复 |
| `:releasekite-compose` `ReleaseKiteUpdateDialogTest` | 10 | 弹窗 5 态、强制/失败逃生、设置行状态、testTag、空 notes、按钮回调 |

### 2.2 新增用例（408，ReleaseKite 泛化、加固与 UI 细节）

> 名称带“新增部分”的测试类只统计本表新增用例；其迁移用例已在 §2.1 计入，完整类计数以测试报告为准（例如 `AppUpdateManagerTest` 117、`SharedPrefsUpdateStoreTest` 13、`ReleaseKiteUpdateDialogTest` 30）。

| 测试类 | 数量 | 覆盖 |
|---|---|---|
| `:releasekite-core` `ReleaseKiteConfigTest` | 13 | 配置校验：仓库格式、镜像格式、资产规则非空、间隔/阈值、文件前缀清洗、`downloadSegments` 范围、默认值对齐契约、0.7.0 `installMode` 默认/切换、0.8.0 `downloadMaxBytesPerSecond` 默认/负值拒绝；0.14.0 自动重试默认/边界/非法值校验 1 |
| `:releasekite-core` `DownloadRetryPolicyTest` | 5 | 0.14.0 下载自动重试策略：失败分类（瞬时传输/限流可重试，其它不可重试）、限流 4× 退避与 maxDelay 截断、±20% 抖动注入与边界、预算 `canAutoRetry`、TTL/剩余等待计算 |
| `:releasekite-core` `InMemoryUpdateStoreTest` | 8 | 测试 store 的接口契约（默认值/可初始化/缓存时间/routeHealth 替换、按通道 ETag 与 clearCache 清理；0.14.0 `DownloadRetryState` 内存往返/清除） |
| `:releasekite-core` `SafeHttpClientTest` | 8 | 统一安全 HTTP：相对重定向、逐跳 host 白名单、Range/Accept/UA 头注入、镜像 host 归一化、最多 5 跳、304 不当作重定向、仅首跳校验器、初始请求专属头只发首跳（ETag 不随重定向） |
| `:releasekite-core` `UpdateDeliveryGuardTest` | 4 | 0.5.1 交付守卫：delivery token 失效/单次交付/确认关窗/撤销、退休 workId 有界与更新 |
| `:releasekite` `DownloadMetricsTest` | 6 | 0.6.0/0.6.1 下载速度/ETA 采样与通知格式化：速度与向上取整 ETA、未知总大小/空闲/回退/非正时间差、完成归零、续传首样本基线、速度/ETA 文案格式 |
| `:releasekite` `AndroidUpdateNotifierTest` | 10 | 0.6.1 通知栏进度文案：速度+ETA、仅速度（未知 ETA）、无样本仅百分比、中文「剩余」文案；0.11.0 更新可用通知中英文标题/文案；0.11.1 缺少 `POST_NOTIFICATIONS` 不崩溃且输出 `ReleaseKite` 警告日志；0.13.0 进度通知暂停 Action、暂停通知/继续 Action/取消、中英文 Action 文案 |
| `:releasekite` `DownloadControlReceiverTest` | 4 | 0.13.0 通知栏暂停/继续：未初始化/未知 action 安全忽略；Receiver 驱动 Manager pause/resume 与 4206 暂停通知生命周期；Init 恢复暂停快照后可继续；0.14.0 冷启动首个 RUNNING 前立即暂停经缓冲后生效 1 |
| `:releasekite-core` `TokenBucketRateLimiterTest` | 4 | 0.8.0 令牌桶：首秒突发与稳态速率、大请求切片、并发申请共享桶、取消中断等待（虚拟时钟） |
| `:releasekite-core` `AdaptiveSegmentPolicyTest` | 3 | 0.6.0 自适应分片策略：文件大小分档、非计量网络默认、慢带宽收缩、未知带宽兜底 |
| `:releasekite-core` `UpdateConfigGeneralizationTest` | 12 | 自定义 APK pattern/checksum/metadata 后缀、可选 checksum（大小校验）、自定义超时/间隔、UA/镜像透传 |
| `:releasekite-source-gitea` `GiteaUpdateSourceTest` | 21 | Gitea API stable/beta、Beta 取非 draft 最高 SemVer（含 prerelease）、Stable 拒绝 draft/prerelease；token 首跳/重定向剥离、异常/空白/缺省 provider 按无 token、digest/`.sha256`、metadata 合并/受信 host/失败回退、403/429/5xx、坏 JSON/非法 tag/全非法 Beta tag→Parse、缺/多 APK、重定向越界、慢响应头/慢 body 取消断连 |
| `:releasekite-source-gitee` `GiteeUpdateSourceTest` | 21 | Gitee API v5 latest/stable 回退列表、Beta desc 最高 SemVer、attach_files 缺/多 APK、无 digest 的 `.sha256` 回退与可选 digest、metadata 合并/未受信 host 跳过/失败回退、access_token query（同 host metadata）与异常/空白/缺省 token、403/429 限流、坏 JSON/附件 JSON、重定向越界、慢响应头/慢 body 取消断连、非法 baseUrl/perPage、access_token URL 编码、同 host 重定向剥离 query token、外部 metadata host 不带 token、`/api/v5` baseUrl 归一化 |
| `:releasekite-core` `UpdateApiAndDownloaderTest` 新增部分 | 43 | 安全链负向、超时/取消语义、单链接多分片（重组/续传/回退/失效/重试/进度单调/清理/空间/只读目录）；0.5.0 新增并发服务端、真正并行分片、416/缺失/非法 `Content-Range` 回退单流、损坏分片重下、SHA 失败清理分段、慢速单流/分片取消断连、**建连/重定向/响应头阶段取消断连**、ETag `If-None-Match`/304 复用缓存、**304 后刷新 `-update.json`**、无缓存 304 失败、源 Release/元数据慢速响应体取消不吞成 Network/默认值、304 元数据失败回退默认 100%/非强制、ETag 仅在 Manager 接受新缓存后提交、0.6.0 自适应分片（非计量网络/大小/带宽估计、计量网络回退单流、逐段重试上限 2 与失败线路冷却）、0.8.0 限速（单流与 1/2/4 分片共享限速器、0 值不创建限速器）；0.8.1 虚拟时钟 1/2/4 分片端到端合计吞吐 |
| `:releasekite-core` `AppUpdateManagerTest`（新增部分） | 84 | 下载终态从 store 刷新 `routeHealth`；后台完成通知；NoRelease 撤回强制缓存；恢复下载失败保持强制；禁用 Beta 不展示旧 Beta 缓存；冷启动/恢复身份竞争；状态管道异常恢复；看门狗/代际回归；安装结果可观测；并发 startDownload 仅入队一次；0.5.0 新增强制校验结果不得覆盖下载态、校验中并发 `onAppResumed` 不重复安装、冷启动立即 checkNow 使用持久化 BETA 通道、失败任务迟到成功忽略、校验中切换通道丢弃旧交付、待安装恢复校验中切通道不安装、安装器挂起返回后旧 Launched 不写标记、旧 Failed 不覆盖新状态、RUNNING 携带速度/ETA 透传；0.7.0 新增安装结果取消/拦截/成功消费、宿主事件流（CheckCompleted/InstallFinished）与安装器版本名传递；0.7.1 新增冷启动重复消费幂等回归 1；0.7.2 同步安装失败发出 InstallFinished(FAILED) 1；0.8.0 M1 暂停/恢复 8（保存进度与取消任务、迟到 Work 隔离、恢复入队与快照清理、重复暂停幂等/dismiss/setChannel 清理、冷启动恢复不自动续传、已安装丢弃快照、暂停拦截未绑定入队、旧 Store 进程内暂停恢复）；0.8.0 M2 DownloadRequest 透传限速 1；0.8.1 暂停版本文件跳过 7 天清理 1；0.11.0 后台周期检查 16（autoCheck 关闭/前台/待安装/暂停/下载中跳过、缓存/节流时间戳、通道、dismissed/灰度/强制优先、UpToDate 清缓存、旧 CheckFailed→Available、失败/NoRelease 映射、source 异常→Network、普通失败保留缓存/phase、通道切换/前台回退竞态丢弃旧结果、dismiss/关闭自动检查/切通道/开始下载取消更新可用通知、不发 UpdateEvent；0.13.0 暂停/继续/清理/Init 恢复通知回调断言、冷启动立即 resume 等 Init 恢复快照 1；0.14.0 重试清理/恢复 9（TTL/非法/通道/配置 Init 清理与唯一 Work 取消、暂停优先、待安装/已安装/安装器已拉起清理、前台/后台检查同目标保留与目标变化/无更新/NoRelease 清理、检查失败保留、新下载/切通道/dismiss/手动 retry 清理、成功/校验失败/不可重试终态失败清理；覆盖 `TC-RESTORE-01..04`、`TC-CLEAN-01..04`）；0.14.0 M1 重试状态机 14（失败先持久化后延迟调度、预算递增/耗尽、入队失败受预算约束、恢复剩余延迟与序号、旧代际/重复 FAILED 隔离、取消入队不复活、退避期间 WAITING 不触发看门狗、活动重试暂停、等待态暂停/dismiss、继续后新预算、计量网络拦截不建/不续 retry、中间失败不计强制失败、手动 retry 重置预算但保留强制计数；覆盖 `TC-RETRY-01`、`TC-RESTORE-05`、`TC-GEN-01..04`、`TC-PAUSE-01..03`、`TC-NET-01/02`、`TC-FORCE-01/02`）；0.14.0 M3 冷启动暂停 1（首个 RUNNING 前暂停缓冲，RUNNING 到达后按真实进度暂停/取消 Work/保存快照/通知；覆盖 `TC-PAUSE-NOTIFY-01`）；0.14.0 审查恢复对账 1（已有 WorkInfo WAITING/RUNNING 接管、FAILED 结算、无 WorkInfo 重排；覆盖 R-GEN-05） |
| `:releasekite` `ReleaseKitePeriodicCheckTest` | 7 | 0.11.0 周期检查：调度前置/最小间隔校验、WorkManager 唯一周期任务间隔/UNMETERED/电量约束/更新、取消、Worker 发更新可用通知且点击不带安装 extra、无更新取消通知、autoCheck 关闭跳过、未初始化 no-op |
| `:releasekite` `SharedPrefsUpdateStoreTest`（新增部分） | 11 | `cache_meta_schema`/`cached_at` 持久化清理、`cached_meta_url`、target prefs 绑定与不串版本、安装器标记原子持久化与清理、按通道 ETag 持久化与 `clearCache` 清除、0.8.0 `PausedDownload` 跨实例往返/清理、0.8.0 扁平与 0.8.1 嵌套暂停快照迁移回归 2；0.14.0 `download_retry` 单 key JSON 往返/清除不影响暂停快照、坏 JSON/schema/字段容错并清除 2 |
| `:releasekite` `ReleaseKiteDownloadWorkerCustomSourceTest` | 3 | Worker 计量网络策略拦截、自定义 host 白名单接线到下载器（真实 Worker 路径）；0.11.1 缺少 `ACCESS_NETWORK_STATE` 安全降级并输出警告日志 |
| `:releasekite` `UpdateDownloadContractTest` | 10 | Worker input/output 键、失败固定字符串编解码（逐类型 wire code）、缺 version 快速失败、常量对齐契约、0.6.0 adaptive segments=0 与非计量开关往返、非法段数安全回退 1/16、0.8.0 `max_bytes_per_second` 往返/缺省 0/负值回退 0 |
| `:releasekite` `WorkManagerUpdateDownloadSchedulerTest` | 14 | 入队前同步 workId、无约束、精确取消、legacy 无目标取消、target 跨调度器/缓存刷新恢复、WAITING/RUNNING/SUCCEEDED target 映射、flow 异常不终止、并发 enqueue、REPLACE 后按绑定任务映射；0.14.0 `enqueueDelayed` 持久化 `initialDelayMillis`、REPLACE 旧延迟任务、新实例恢复 target、按 workId 取消、负延迟归零 1 |
| `:releasekite` `ReleaseKiteFacadeTest` | 6 | `initialize` 幂等、读取宿主版本名/版本号；0.5.0 新增自定义 `UpdateSource` 注入、HTTPS `releasesApiBase` 生效（连接失败归类 Network）；0.7.2 自定义 `UpdateInstaller` 注入与默认 `installMode` 装配 |
| `:releasekite` `AndroidApkValidatorSignatureTest` | 3 | API 28+ `signingInfo` 优先、缺失时回退 deprecated `signatures`、无签名信息返回空 |
| `:releasekite` `AndroidUpdateInstallerTest` | 5 | 安装权限 API 守卫、FileProvider/Intent 路径、0.7.0 PackageInstaller 模式权限前置守卫、0.7.2 PackageInstaller 会话提交；0.11.1 缺少 `REQUEST_INSTALL_PACKAGES` 返回 `PermissionRequired` 并输出警告日志 |
| `:releasekite` `InstallOutcomeReceiverTest` | 5 | 0.7.0 PackageInstaller 状态映射、结果跨 Store 实例持久化、pending user action 不落终态、`MY_PACKAGE_REPLACED` 记录成功；0.7.2 接收器后台落盘与无安装标记外部更新忽略 |
| `:releasekite` `ReleaseKiteDownloadWorkerForegroundTest` | 3 | Android 12+ FGS 启动异常降级、不把通知失败误报成 Network、取消语义 |
| `:releasekite` `ReleaseKiteForegroundTrackerTest` | 3 | 多 Activity 引用计数：A/B 重叠保持前台、全部 stop 后后台、clamp 不为负 |
| `:releasekite-compose` `ReleaseKiteUpdateDialogTest`（新增部分） | 20 | testTag、空 notes 占位、无 publishedAt、按钮回调、失败文案全覆盖、安装未完成引导、下载速度/ETA 与仅速度分支、0.7.0 安装拦截细分原因与系统 detail、0.8.0 M3 暂停/继续按钮回调；0.14.0 重试等待文案/无障碍进度描述 1 |
| `:releasekite-compose` `ReleaseKiteUpdateRowTest` | 19 | 行内 phase 文案、下载速度/ETA 与仅速度分支、0.8.0 M3 暂停态行文案与不可点、0.7.0 安装取消/拦截/失败/未知行文案、下载/校验/待安装权限不可点、点击触发检查；0.14.0 重试等待行文案与不可点 1 |
| `:releasekite-compose` `ReleaseKiteSettingsSectionTest` | 8 | 两个开关回调、Beta 隐藏、重置线路、线路健康文案 |
| `:releasekite-compose` `ReleaseKiteUpdateDialogZhTest` | 20 | 中文资源：弹窗/强制/失败/权限/安装未完成/行/设置区、下载速度与「剩余」ETA、校验详情、准备提示、设置行速度/ETA、0.7.0 安装取消中文提示/detail 与取消/拦截/失败行文案、0.8.0 M3 中文暂停标题/提示/继续按钮与暂停行文案；0.14.0 中文重试等待文案 1 |
| `:releasekite-compose` `ReleaseKiteFormattingTest` | 6 | 字节/日期/速度/ETA 格式化、进度百分比边界 |
| `:releasekite-compose` `ReleaseKiteUpdateDialogCancellationTest` | 17 | 取消规则闭环：DialogProperties 语义、不可取消负向交互、可取消正相对照（返回键/点外部真实事件）、0.8.0 M3 暂停态返回键/点外部不可关闭 |
| `:releasekite-compose` `ReleaseKiteHostLifecycleTest` | 2 | Host 移除/重挂与 STOP 后销毁的前台引用平衡 |

## 3. 门禁命令

```bash
# 0) 本机 JDK 21（macOS）：系统 Java 25 不被 Gradle 8.14.3 支持
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"

# 0.5) 工具/文档脚本校验
python3 scripts/test-release-metadata.py
python3 scripts/test-publish-workflow.py
python3 scripts/test-maven-central-workflow.py
python3 scripts/test-site-links.py
python3 scripts/test-skills.py
python3 scripts/test-custom-source-tool.py

# 1) 五个模块单测（CI 同款）
./gradlew :releasekite-core:test :releasekite:testDebugUnitTest :releasekite-compose:testDebugUnitTest :releasekite-source-gitea:test :releasekite-source-gitee:test

# 2) Debug 示例构建
./gradlew :sample:assembleDebug

# 3) Release 门禁：库 AAR + Gitea/Gitee JAR + sample（R8/minify + resource shrink）
./gradlew :releasekite:assembleRelease :releasekite-compose:assembleRelease :releasekite-source-gitea:jar :releasekite-source-gitee:jar :sample:assembleRelease

# 4) lint（error 级阻断；debug + release 变体）
./gradlew :releasekite:lintDebug :releasekite-compose:lintDebug :sample:lintDebug
./gradlew :releasekite:lintRelease :releasekite-compose:lintRelease :sample:lintRelease

# 5) 发布到本地 Maven（验证坐标/产物）
./gradlew :releasekite-core:publishToMavenLocal :releasekite:publishToMavenLocal :releasekite-compose:publishToMavenLocal :releasekite-source-gitea:publishToMavenLocal :releasekite-source-gitee:publishToMavenLocal
```

CI（`.github/workflows/ci.yml`）在每次 push/PR 执行：JDK 21 + Android SDK + Gradle wrapper 校验 →
发布/文档脚本回归（含 Maven Central workflow 模拟）→ 五模块单测 → `:sample:assembleDebug` → debug lint → 库 `assembleRelease` + `:releasekite-source-gitea:jar` + `:releasekite-source-gitee:jar` + `:sample:assembleRelease`
（R8/资源裁剪门禁）→ release lint → 五模块 `publishToMavenLocal`；任一步失败会上传
`build/reports/**`、`build/test-results/**` 与构建产物报告。
Maven Central 的真实上传由独立的 `publish-maven-central.yml` 在 GitHub Release published 时执行，
需要 Central Secrets；本地可用 `-PMAVEN_CENTRAL_PUBLISH=true` + 测试 GPG key 运行 `nmcpZipAggregation`
并用 `scripts/validate-maven-central-bundle.py` 校验 staging bundle。

**本地门禁通过标准**：以上命令全部 `BUILD SUCCESSFUL`，无失败/错误级 lint。不要求
`clean`（构建缓存在 CI 有独立环境；本地增量即可）。

## 4. 真机验收清单

> 改编自 ZhiBox [`APP_UPDATE_MANUAL_QA.md`](https://github.com/IAmKings/ZhiBox/blob/main/docs/product/APP_UPDATE_MANUAL_QA.md)。
> 库本身没有「版本」，因此端到端安装验收需要在**宿主应用**（或接入发布链路的 sample）上做：
> `sample` 默认只能验证「检查 → 弹窗 → 下载 → SHA/包名/签名拦截」，无法完成自更新安装
> （versionCode=1 且没有历史版本）。若要在 sample 上走完整链路，请把
> `sample/build.gradle.kts` 的 applicationId/version 接到发布模板，连续发布两个版本。

### 4.0 放行标准

1. 普通更新全链路（检查→弹窗→下载→校验→安装→版本正确）在 ≥2 台真机、2 种网络通过；
2. 灰度 **0% 不弹窗 / 100% 弹窗** 两个边界确定通过（中间比例抽样记录）；
3. 强制更新：不可取消、安装后解除、连续失败 3 次可暂时退出、重启后仍强制；
4. Beta：stable 看不到 prerelease，开启 Beta 后可见；
5. 受限网络下 APK 与 `-update.json` 都能镜像回退（灰度/强制仍生效）；
6. 通知被拒时后台下载继续、回前台自动续装；
7. 0 个 P0 缺陷；P1 缺陷有记录与规避方案。

### 4.1 环境与证据

- 设备 A：正常网络（可直连 GitHub），Android 13+，可清空数据；
- 设备 B：受限网络（直连 GitHub 资产超时），不同厂商/系统；
- 设备 C：可清空备用机（强制更新/失败逃生/降级）；
- 工具：`adb`（安装/截图/logcat/dumpsys）、`gh` CLI、Release 页面；
- 记录：型号/系统/网络/起始→目标版本/APK SHA-256/时间/截图或录屏；
- 异常日志：`adb logcat -d | grep ReleaseKite`、
  `adb shell dumpsys notification --noredact`、
  `adb shell dumpsys package <applicationId>`。

### 4.2 发布物准备（由发布负责人）

- 用正式流水线构建：tag 与 `versionName` 一致、release keystore 与历史版本一致；
- 内测建议发 prerelease（tag 含 `-`），避免影响 stable 用户；
- 产物必须包含：APK、`.sha256`、`-update.json`（mapping 可选）；
- 三种演练场景各自独立 tag（详见 [`RELEASE_PIPELINE.md`](RELEASE_PIPELINE.md) §6）：
  普通 Beta（`rolloutPercent=100`、`minSupportedVersion` 低）、灰度 drill（0/100）、
  强制 drill（`minSupportedVersion=目标版本`）；
- 演练后删除临时 Release/tag、恢复 policy，确认 `releases/latest` 未被污染。

### 4.3 普通更新（P0）

| 用例 | 步骤 | 预期 |
|---|---|---|
| R-01 首次启动自动检查 | 安装较旧稳定版，清除应用数据后首次启动 | 24h 内自动查询并弹窗（版本/大小/日期/说明）；`releasekite_update` 写入时间戳 |
| R-02 24h 节流与开关 | 关闭弹窗→多次冷启动；设置区关闭「自动检查」→冷启动 | 24h 内不重复自动弹窗；关闭后不联网、不展示缓存；手动检查仍可用 |
| R-03 手动检查与取消 | 设置行/设置区连续点「检查更新」 | 取消在途任务并以最新结果刷新；`UpToDate` 内联「已是最新」，失败内联可重试 |
| R-04 前台下载 + 安装 | 点「立即更新」→ 观察进度 → 安装 | 下载/校验不可取消（返回键无效）；进度/大小正确；校验后拉起系统安装器；安装后版本=目标版本、数据保留、无签名错误 |
| R-04b 离线点更新（继承 ZhiBox v0.1.17-beta.2 看门狗/网络预检语义） | 飞行模式点「立即更新」 | 快速进入可重试的「网络不可用」，不得永久停留「正在下载 0%」；恢复网络重试可续传 |
| R-05 后台下载 + 通知 | 开始下载后 Home/锁屏 | 通知栏进度；完成后通知「更新已下载」；点通知进入应用并拉起安装器 |
| R-06 跨进程续传 | 下载中 `adb shell am force-stop <applicationId>`，重新进入 | `.part` 续传（进度不归零），最终 SHA/签名通过；若走镜像续传仍生效 |
| R-07 未知来源权限 | 系统关闭「安装未知应用」→ 完成下载 | 弹「需要安装权限」→「去设置」→ 授权返回后自动续装，无需重新下载 |
| R-08 失败与安全拦截 | 下载中断网；构造错误 SHA/换签名 APK | 可读失败原因 + 可重试；SHA 不符/签名不符/包名不符均拒绝安装并提示安装包无效 |
| R-09 设置行/设置区状态 | 逐 phase 观察设置行 | 状态内联正确；下载/校验中行不可点；自动检查/Beta 开关持久化 |
| R-10 自更新后误弹「更新失败」回归（继承 ZhiBox v0.1.12 修复） | 连续两个版本自更新完成后重启 | 不出现「更新失败」；显示「已是最新」；旧 SUCCEEDED 被静默清理 |
| R-11 暂停/跨进程恢复（0.8.0） | 分片下载中点击「暂停」→ `adb shell am force-stop` → 重新打开 → 点「继续下载」 | 暂停后分片字节冻结、UI 显示「已暂停」与已下载/总大小；重启后恢复暂停态并保留分片；继续后从断点增长并清除暂停快照 |
| R-12 全局限速（0.8.0） | 配置 `downloadMaxBytesPerSecond=300000`、`downloadSegments=4` 下载大文件 | 4 分片共享令牌桶，长期平均受上限约束（允许首秒 1 秒配额突发）；0 值走不限速路径；严格上限以虚拟时钟确定性测试为准 |
| R-13 下载网络策略（0.9.0） | 配置 `downloadNetworkPolicy=UNMETERED_ONLY`，在移动网络点「立即更新」，再切 Wi‑Fi 重试 | 移动网络不启动下载/不消耗流量，弹窗/设置行显示 Wi‑Fi 专属提示；强制更新不计入失败逃生次数；切 Wi‑Fi 重试后正常开始 |
| R-14 自定义/私有源（0.9.0） | 配置自定义 `UpdateSource` + `downloadHostAllowlist`（公共/预签名源），或注入 `downloadScheduler` + `HttpUpdateDownloader.requestHeadersProvider`（鉴权源） | 版本发现→下载→SHA/签名校验→安装全链路成功；未列入 host 被拒绝；鉴权头仅首跳、重定向不携带、不落盘/日志 |
| R-15 Gitea 可选源（0.10.0+） | 配置 `GiteaUpdateSource` + `downloadHostAllowlist`（公共资产）或 `downloadScheduler`（私有鉴权资产），覆盖 stable/beta | Stable 拒绝 draft/prerelease；Beta 忽略 draft 并取含 prerelease 的最高 SemVer（非 draft tag 全不可解析→`Parse`）；token 仅首跳、不落盘/日志；`digest`/`.sha256` 校验与 `-update.json` 合并生效；缺失/多 APK/坏元数据按约定处理 |
| R-16 后台周期检查（0.11.0） | `Application` 中 `initialize` 后调用 `ReleaseKite.schedulePeriodicCheck(context, 15..360)`（可指定 `unmeteredOnly=false`），等待周期触发或在测试中触发 Worker；验证通知/点击行为、autoCheck 关闭、前台/下载中、通道/灰度/dismissed/强制与取消周期任务 | 默认仅非计量网络且电量不低时执行；发现可提示新版本发「发现新版本」通知（ID 4204，点击只打开宿主、不带安装 extra）；无更新/灰度未命中/dismissed/NoRelease 取消通知；autoCheck 关闭不联网；后台检查不打断下载/安装，后台非 busy 时同步可展示 UI phase 与缓存（不发 `UpdateEvent`）；dismiss/关闭自动检查/切通道/开始下载/Worker Skipped 取消更新可用通知；`cancelPeriodicCheck` 取消唯一周期任务 |
| R-17 Gitee 可选源（0.12.0） | 配置 `GiteeUpdateSource` + `downloadHostAllowlist=setOf("gitee.com","foruda.gitee.com")` + `.sha256` 附件，覆盖 stable/beta | 公开仓库匿名可用；Stable 对 prerelease latest 回退列表取最高非预览 SemVer；Beta 按 desc 最高 SemVer（含 prerelease）；附件走 `attach_files`；无 digest 时 `.sha256`/`NoChecksum`；403/429 限流映射；token 仅 query 且异常/空白按无 token；CDN Range 回退单流；缺失/多 APK/坏 JSON 按约定处理 |

### 4.3.1 Gitea 真实实例端到端验证记录（2026-12-30，0.10.1 审查修复）

- 环境：本机真实 **Gitea 1.24.6** HTTPS 实例（SQLite；自签证书仅用于本次验证，不提交证书/密码），仓库 `rkadmin/rk-e2e-public`（公开）与 `rkadmin/rk-e2e-private`（私有），各创建 release `v1.2.3` 并上传 `app-release.apk`、`app-release.apk.sha256`、`app-release-update.json`。
- 公开仓库：`GiteaUpdateSource` 无 token 调用 stable 与 beta 均成功得到 `1.2.3`（beta 选中 stable release → `UpdateChannel.STABLE`）；`.sha256` 回退 URL 与 `-update.json` 合并（rollout 35、minSupportedVersion 1.0.0）正确；公开资产匿名下载 200（64B）。
- 私有仓库：无 token 调用 stable → `NoRelease`（Gitea 返回 404）；`tokenProvider` 返回 `Authorization: token` 时 stable 成功并合并 metadata（rollout 35）；资产下载无 token 404、带 token 200，SHA-256 与上传文件一致。
- 边界：Gitea 1.24.6 的 Attachment 响应不返回 `digest`，模块正确回退同名 `.sha256` 资产；本次验证覆盖真实 Gitea API/metadata/附件鉴权链路，Android 安装器与 UI 全链路仍按 R-15 真机验收执行。

### 4.3.2 Gitee 公开 API/附件实测记录（2026-12-30，0.12.0；测试计数含 0.12.1 补测）

- 公开 Release 查询（无 token）：`GET https://gitee.com/api/v5/repos/mindspore/mindspore/releases/latest` 返回 200（`v2.7.2`）；`GET https://gitee.com/api/v5/repos/mindspore/mindspore/releases?page=1&per_page=5` 返回 200 数组。`macrozheng/mall-admin-web` release `v1.0.0`（id `286691`）的最新查询 200。
- 公开附件（无 token）：`GET https://gitee.com/api/v5/repos/macrozheng/mall-admin-web/releases/286691/attach_files` 返回 200，3 个附件 `admin.zip`（4,667,579B）、`node_modules.zip`（57,704,597B）、`admin-swarm.zip`（4,542,236B）；字段为 `id/name/size/uploader/browser_download_url`，**无 digest**。
- 匿名下载：对 `browser_download_url` 发起匿名 HEAD/GET → HTTP 200，并重定向到 `https://foruda.gitee.com/attach_file/...` 签名地址；对附件 URL 带 `Range: bytes=0-15` 请求返回 200 全量且无 `Content-Range`（当前不保证 Range/分段续传）。
- prerelease 行为：`GET https://gitee.com/api/v5/repos/halo-dev/halo/releases/latest` 返回 200，tag `v2.23.0-beta.1`、`prerelease=true`（证明 Gitee latest 可能为预发布，Stable 需回退非预览列表）。
- 限流：响应头 `X-RateLimit-Limit: 60`、`X-RateLimit-Remaining`；连续探测耗尽后返回 `403 Rate Limit Exceeded`（客户端映射 `Http(403, rateLimited=...)`/429）。
- 模块测试：`GiteeUpdateSource` 的稳定/列表回退、附件/`.sha256`、metadata、token query、403/429 限流/Parse/取消断连由 `GiteeUpdateSourceTest` 21 例 Mock HTTPS 覆盖（0.12.0 原 17 例，0.12.1 补强 4 例）。
- 真实端到端边界：本次尝试用 `GiteeUpdateSource` 调用公开仓库时，Gitee 匿名 API 仍返回 `403 Rate Limit Exceeded`（此前探测已耗尽限额且窗口未恢复），因此**未完成模块级在线端到端**；已完成上方的裸 API/`attach_files`/匿名下载真实探测。私有仓库 token 实测需宿主凭据；模块在线端到端与私有 token 均列为后续可选验证项，不阻塞公开实现与 17 例契约测试（0.12.1 补强至 21 例）。

### 4.4 Beta 通道（P0）

| 用例 | 步骤 | 预期 |
|---|---|---|
| B-01 stable 不可见 prerelease | 关闭 Beta，只有 `vX.Y.Z-beta.N` 时手动检查 | 显示「已是最新」；`releases/latest` 不返回 prerelease |
| B-02 开启 Beta 可见 | 打开「接收预发布版本」→ 手动检查 | 弹窗展示当前→beta；可下载安装（同签名） |
| B-03 Beta → 正式版 | 正式版 semver 高于 beta 时，Beta 客户端检查 | 能收到正式版；关闭 Beta 后不再显示 beta |

### 4.5 灰度（P0 边界）

| 用例 | 步骤 | 预期 |
|---|---|---|
| G-01 rollout=0 | 发布 rollout 0 的 drill，手动检查 | 设置行显示「正在分批推送（0%）」，**无弹窗**、不自动下载；多次检查一致；不写 dismissed |
| G-02 rollout=100 | 新建 rollout 100 的 release，手动检查 | 正常弹窗、可下载安装 |
| G-03 强制优先于灰度 | `rolloutPercent=0` + `minSupportedVersion=目标版本` | 仍弹强制更新（不可取消） |
| G-04 中间比例抽样（P1） | rollout=10/50，≥5 台全新安装 | 命中弹窗/未命中只提示分批推送；不要求精确比例，但不得出现「未命中却弹窗下载」等反向错误 |
| G-05 灰度缓存刷新（继承 ZhiBox v0.1.17 缓存 TTL） | rollout=0 检查后改 100（或等 6h TTL）再看 | 自动/手动重新检查后能变为可更新，不永久停留在 pending；调低后 TTL 到期不再弹 |

### 4.6 强制更新（P0，仅可清空设备）

| 用例 | 步骤 | 预期 |
|---|---|---|
| F-01 强制弹窗 | policy `minSupportedVersion=目标版本`，手动检查 | 标题「需要更新」+ 重要修复提示；无「稍后」；返回键/点外部不关闭；绕过 dismissed 与灰度 |
| F-02 强制下载安装 | 点「立即更新」→ 下载→校验→安装 | 安装后版本=目标；再次检查显示最新 |
| F-03 失败逃生与重启 | 连续制造 3 次下载失败；点击「暂时退出」后重启 | 第 3 次后出现「暂时退出」；重启后仍弹**不可取消**的强制弹窗（缓存 forced 不丢失）；未失败时无退出入口 |
| F-04 元数据异常 | 删除/破坏 `-update.json`，或写非法 `minSupportedVersion` | 回退 100%/非强制（普通更新），不得误强制/锁死 |
| F-05 恢复 | 删除 drill Release/tag、恢复 policy、清数据 | 不再强制；latest 正常 |

### 4.7 镜像/受限网络（P0 至少一台）

| 用例 | 步骤 | 预期 |
|---|---|---|
| N-01 APK 镜像回退 | 直连 GitHub 资产超时（国内网络） | 自动镜像回退；最终 SHA/签名通过，安装成功 |
| N-02 `-update.json` 镜像回退 | 同网络下检查灰度/强制版本 | 元数据仍生效（不因直连超时回退默认值） |
| N-03 线路诊断 | 设置区查看「更新线路」/重置线路后重查 | 显示直连/镜像健康状态；重置后重新排序；无额外探测请求 |

### 4.8 通知被拒 / 续传 / 历史状态（P1）

| 用例 | 步骤 | 预期 |
|---|---|---|
| N-04 通知权限拒绝 | Android 13+ 拒绝通知→后台下载 | 下载继续且无通知；回到前台自动校验并拉起安装器 |
| H-01 历史 FAILED 回放 | 下载失败后杀进程重启 | 历史 FAILED 被静默忽略（不重复弹失败）；同会话失败仍正常提示 |
| H-02 冷启动状态保护 | 下载中/校验中/待安装权限时重启 | 状态不被「检查更新」或缓存展示覆盖；安装器可恢复 |
| H-03 重复 SUCCEEDED | 安装器已拉起/取消安装后重启 | 不重复拉起安装器；待安装/权限状态不被清空 |
| H-04 取消系统安装后重启 | 系统安装器点取消 → 重启应用 | 不自动再次拉起安装器（`installerLaunchedVersion` 生效）；手动检查可重新提示 |

### 4.9 证据记录模板

| 用例 | 设备/系统/网络 | 起始→目标 | 操作 | 结果 | 证据 |
|---|---|---|---|---|---|
| R-01 | A/Android 14/Wi‑Fi | 1.2.0→1.2.1 | 清数据首启 | 自动弹窗/版本正确 | 截图 |
| G-01 | B/Android 14/移动 | 1.2.1→1.2.2-qa.1 | 手动检查 | 分批推送 0%、无弹窗 | 截图 |
| F-01 | C/Android 13/Wi‑Fi | 1.2.1→1.2.2-force.1 | 手动检查 | 需要更新、不可取消 | 录屏 |
| N-01 | B/Android 14/移动 | 1.2.0→1.2.1 | 下载 | 镜像回退 + SHA/签名通过 | 截图/logcat |

归档到发布记录；P0 用例全过 + P1 无阻塞缺陷才可放行。

## 5. 常见坑（来自 ZhiBox 实战 + 本库泛化）

- **不要只覆盖同名 `-update.json` 后立刻验证**：CDN 边缘可能返回旧值（客户端有 cache-buster
  + 6h 重校验，但仍建议新建 Release/资产）；
- **Beta tag 必须含 `-`**：否则 `releases/latest` 会把 Beta 当正式版；
- **灰度/强制基线版本要足够新**：很老的宿主版本可能不解析 `-update.json`；
- **厂商安装器差异**：MIUI/OPPO 可能多「未知来源」「风险确认」步骤，预留操作时间；
- **通知被拒不是失败**：下载继续，回前台自动续装，需要单独验证；
- **强制状态会缓存**：不要在不可清空设备做强制演练；
- **force-stop ≠ Home**：Home/锁屏 WorkManager 继续；force-stop 会取消任务，重进后恢复续传；
- **降级不覆盖**：versionCode 降低会被系统拒绝；历史版本测试先卸载；
- **示例下载会被拒绝**：`sample` 下载真实 ZhiBox APK 时包名/签名不符属于预期安全拦截；
- **`assembleDebug` 不 clean**：本地迭代直接增量构建即可；CI 环境全新构建；
- **release 变体也要跑**：sample 的 `assembleRelease` 开启 R8/minify + 资源裁剪，
  是库 consumer rules/WorkManager Worker 在混淆下可用的回归门禁（不能只测 debug）；
- **示例 demo 关闭元数据**：sample 的 `metadataAssetSuffix = null` 是防止 `0.0.1` 命中
  真实仓库 `minSupportedVersion` 而被强制锁死；真实接入不要照抄。

## 6. 当前自动化基线（0.14.0）

- `:releasekite-core:test`：266 例（纯 JVM，秒级；0.5.x 基线 177 + 0.6.0 新增 8 + 0.7.0 新增 5 + 0.7.1 修复回归 1 + 0.7.2 复审修复 1 + 0.8.0 M1 暂停/恢复 8 + 0.8.0 M2 限速 8 + 0.8.1 复审修复 2 + 0.9.0 下载源/网络策略 5 + 0.9.0 审查修复 2 + 0.11.0 后台周期检查 16 + 0.13.0 冷启动暂停恢复回调 1 + 0.14.0 `DownloadRetryState` 1 + 0.14.0 清理/恢复/配置校验 10 + 0.14.0 M1 重试策略/状态机 19 + 0.14.0 M3 冷启动暂停 1 + 0.14.0 审查恢复对账 1）
- `:releasekite:testDebugUnitTest`：92 例（Robolectric/WorkManager；0.5.x 基线 41 + 0.6.0 新增 7 + 0.6.1 新增 5 + 0.7.0 新增 5 + 0.7.2 新增 4 + 0.8.0 M1 暂停快照持久化 1 + 0.8.0 M2 契约 1 + 0.8.2 复审迁移回归 2 + 0.9.0 契约/facade 2 + 0.9.0 审查修复 Worker 2 + 0.11.0 周期检查/通知 9 + 0.11.1 权限日志 3 + 0.13.0 通知栏暂停/继续 6 + 0.14.0 `download_retry` 持久化 2 + 0.14.0 M2 延迟调度 1 + 0.14.0 M3 冷启动暂停 1）
- `:releasekite-compose:testDebugUnitTest`：102 例（Robolectric Compose，中英双语；0.5.x 基线 77 + 0.6.0 新增 4 + 0.6.1 新增 3 + 0.7.0 新增 4 + 0.8.0 M3 新增 7：弹窗暂停/继续 2、取消保护 2、行 1、中文 2 + 0.9.0 网络策略文案 4 + 0.14.0 M2 重试等待 UI 3）；
- `:releasekite-source-gitea:test`：21 例（纯 JVM + Mock HTTPS；0.10.0 Gitea 可选源 + 0.10.1 审查修复：API/Beta/SemVer/token/metadata/错误映射/取消断连）；
- `:releasekite-source-gitee:test`：21 例（纯 JVM + Mock HTTPS；0.12.0 Gitee 可选源：latest prerelease 回退、Beta desc 最高 SemVer、attach_files、`.sha256`、access_token query、metadata、限流/Parse/取消断连）；
- 合计 502 例，0 失败为门禁。

> 用例数随实现演进可能增加；以测试源码中的 `@Test` 计数与 CI 报告为准。
> 0.14.0 的测试用例见 [0.14.0 M0 设计](0.14.0_M0_DESIGN.md) §10；`TC-CLASS-01..03`、`TC-POLICY-01/02`、`TC-RETRY-01`、`TC-STORE-01/02/03`、`TC-RESTORE-01..05`、`TC-CLEAN-01..04`、`TC-GEN-01..04`、`TC-PAUSE-01..03`、`TC-NET-01/02`、`TC-FORCE-01/02`、`TC-SCHED-01`、`TC-WORKER-01`、`TC-UI-01`、`TC-PAUSE-NOTIFY-01/02` 已实现；0.14.0 计划测试全部落地。

## 复审回归（2026-10-30）

- Manager：旧任务的 id 绑定晚于新重试时，拒绝提交旧任务。
- WorkManager：回调拒绝后，新任务及其持久化目标保持不变，旧 id 未入库。
- Host：移除/重挂正确归还前台计数；STOP 后再 dispose 不会扣除其它窗口的引用。
- 发布策略：`python3 scripts/test-release-metadata.py` 另有 2 个 Python 测试，覆盖缺失、null、空串、合法版本与非法版本。CI 自动运行。

## 发布与文档工具回归

```bash
python3 scripts/test-publish-workflow.py
python3 scripts/test-maven-central-workflow.py   # 9 例：Maven Central 发布/幂等/校验/失败分支
python3 scripts/test-site-links.py
python3 scripts/test-custom-source-tool.py   # 4 例：自定义源 manifest/APK/update.json 校验
```

以上 25 个脚本测试已加入 CI。发布测试通过本地 curl/Gradle 替身执行发布流程脚本，
覆盖全部缺失、全部存在、部分模块已发布、POM/二进制不完整、HTTP/传输错误、发布失败及发布后制品缺失；不会上传或覆盖远程包。
站点测试使用独立临时目录，覆盖嵌套页面的站点根路径、相对路径、查询参数/锚点、根首页和真实缺失资源。
