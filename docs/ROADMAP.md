# ReleaseKite 路线图与发布计划

> 本文件是最新已发布版本（0.14.0）与历史版本（0.13.0 及之前）的唯一进度与范围事实源：范围变更、里程碑完成与验收结果都回写到本页。
> 最新发布：**0.14.0（下载可靠性收口，已发布）**；最近更新：2027-01-01
>
> **当前状态（2027-01-01）**：**0.14.0 已发布**（`VERSION_NAME=0.14.0`、tag `v0.14.0` → `1834191`，
> Release 🚀 https://github.com/IAmKings/ReleaseKite/releases/tag/v0.14.0）；完整本地发布门禁通过（502 例），
> 双轴审查通过（Standards 无阻塞；Spec 复核确认 R-GEN-05 阻塞项已由 `5698723` 修复并复核）；
> CI `53121280049` / Docs `53121279998` / Publish GitHub Packages `53121303350` / Maven Central `53121303354` 均 success；
> GitHub Packages 10 个 0.14.0 制品内部回读 200；Maven Central 五模块 25 个制品回读 200；
> JitPack `ok`（commit `1834191`，五模块），15 个制品回读 200；文档站显示「当前版本 v0.14.0」。0.13.0 发布记录保留在下方。

## 0.14.0 下载可靠性收口（已发布）

**状态：0.14.0 已发布（2027-01-01）。M1 Core、M2 Android 调度/UI、M3 冷启动立即暂停、M4 文档/门禁/双轴审查与发布全部完成；双轴审查通过（Standards 无阻塞；Spec 复核确认 R-GEN-05 阻塞项已由 `5698723` 修复）；完整门禁 502 例通过；tag `v0.14.0`、GitHub Release、Maven Central/GitHub Packages/JitPack 与文档站验证全部通过。**

### 目标

在不破坏现有公开 API、手动重试语义和发布渠道的前提下，把下载失败从“单次任务内线路重试 + 用户手动 `retry()`”升级为**跨任务、有限次、带退避的自动恢复**；同时关闭 0.13.0 通知栏审查留下的“冷启动立即暂停”非阻塞边界。版本定位为 **下载可靠性收口**，不扩展多 APK、Play 适配或运行时限速调整。

### 范围

#### Must（P1，阻塞 0.14.0）

1. **跨任务自动重试/退避**
   - **失败分类（实现前在设计中确认最终 allowlist）**：仅对可恢复的传输失败自动重试，核心为 `Timeout`、`Network`、HTTP 5xx、限流（`Http` 且 `rateLimited=true` / HTTP 429，限流可使用更长退避）；明确不自动重试 `NoRelease`、`Parse`、`IncompleteRelease`、`NoChecksum`、`ChecksumMismatch`、`ApkInvalid`、`InsufficientSpace`、`FileUnavailable`、`InstallPermission`、`Cancelled`、`ReleaseUnavailable` 以及非限流 4xx；所有分类由 core 统一判断，不能按文案/异常 message 猜测。
   - **有限次数与退避**：默认自动重试次数有上限（建议 2 次，即首次失败之外最多 2 次自动重试），指数退避 + 抖动，避免固定间隔重试风暴；新增配置项追加在 `ReleaseKiteConfig` 末尾并带默认值（是否允许 `0` 关闭及具体默认参数名在设计评审敲定），负数/超界构造时拒绝；保留现有手动 `retry()` 行为。
   - **状态与事件**：重试耗尽或不可恢复时才进入最终 `DownloadFailed` 并发出失败事件；自动等待期间不得让用户误以为任务已终态；优先通过向后兼容的可选字段/状态表达等待/重试信息，避免新增会破坏消费者穷举 `when` 的 `UpdatePhase` sealed 子类（最终模型在设计评审确认）。
   - **跨进程与代际**：记录当前自动重试次数、下一次重试时间与失败分类/版本身份，进程重启后可恢复/继续未完成的退避计划；新下载、新版本检查、手动 `retry()`、取消或切换通道按约定重置；禁止旧代际/旧 Work 的迟到回调触发重复重试或重复入队。
   - **边界交互**：暂停时不得继续自动重试，继续后按既定快照/退避语义续传；`DownloadNetworkPolicy.UNMETERED_ONLY` 拦截不消耗重试次数、不启动任务（延续 0.8.0 语义）；与强制更新 `forcedEscapeFailures` / “暂时退出”计数协同，自动重试不得绕过强制逃逸阈值或跳过 `ReleaseUnavailable`/清除缓存规则。
   - **测试**：失败分类矩阵（可重试/不可重试逐项断言）、最大次数、指数退避与抖动（确定性时钟）、跨进程恢复、暂停/继续/取消/切通道/新检查/新下载、计量网络拦截、强制更新失败计数、旧任务迟到事件、Worker/调度器路径与 R8 consumer smoke。

2. **通知栏冷启动立即「暂停」边界**
   - 解决 0.13.0 复审记录的非阻塞边界：进程被通知广播冷启动时，Manager 尚未观察到活动下载的 `WorkState.RUNNING` 前，首次点击「暂停」不能静默丢失。实现前评审确定是等待首个 `RUNNING`/`Downloading` 状态还是在 Manager 内缓冲等待动作；不得影响 0.13.0 已修复的冷启动「继续」路径。
   - 补 core 冷启动/首个 WorkState 前暂停测试，以及 Android `DownloadControlReceiver` 冷启动立即暂停测试；保持 `exported=false`、无配置/token 的广播安全边界。

#### Should（P2，争取但不阻塞）

- **限速上限可观测性**：仅在通知栏/Compose 展示配置的 `downloadMaxBytesPerSecond` 上限（0 时显示不限速或按设计省略），不改变运行中限速器，不做运行时调整；若设计确认无界面/兼容风险再纳入。

#### Out of Scope（0.14.0 明确不做）

- 运行时动态调整限速（重建 Work/更新令牌桶）——单独立项；
- 多 APK / ABI / App Bundle / split APK 选择；
- 增量/差分更新；
- 推送触发/服务端；
- Play In-App Updates 适配器/Google Play 合规路径（按需求另立版本）；
- 更多 UI 语言；
- Maven Central 真实 API 文档（Dokka）与发布渠道改造（0.13.0 已上线 Central 自动发布，0.14.0 沿用）。

### 兼容与约束

- 新增公开配置参数必须放在构造器/函数末尾且有默认值；旧位置参数调用、旧自定义 `UpdateStore`/`UpdateNotifier` 保持源码兼容；
- 不新增必填 `UpdateStore` 方法；如需要持久化重试状态，使用带默认实现的接口方法或宿主 store 兼容层；
- 不新增权限、不引入新第三方运行时依赖；WorkManager 重调度/退避沿用现有调度器契约，必要时新增可注入时钟/策略便于确定性测试；
- 不改动 0.13.0 的三渠道发布配置与 Secrets；0.14.0 发布时沿用 Maven Central/GitHub Packages/JitPack 流程；
- 所有行为变更先补/同步测试与 canonical docs，遵循项目“小步提交、完整门禁、双轴审查后发布”流程。

### 验收标准

1. **自动重试正确性**：可恢复失败在有限次数内按指数退避自动重试；不可恢复失败不重试且分类与 `UpdateFailure` 一致；无重试风暴、无重复任务/重复入队。
2. **状态与持久化**：重试等待/恢复/耗尽状态可观测；跨进程重启可恢复计划；暂停、取消、切换通道、新检查/下载、手动重试、旧代际回调与强制更新计数语义均有确定性测试。
3. **网络策略与安全**：`UNMETERED_ONLY` 拦截不消耗重试且不启动下载；不绕过 `forcedEscapeFailures`；不引入新权限/凭据泄漏，通知与日志不输出敏感信息。
4. **通知栏冷启动暂停**：冷进程立即点击暂停在首个 WorkState 到达前后均有确定行为且不丢失动作，继续路径与 0.13.0 测试不回退。
5. **兼容性**：旧构造器调用、旧自定义 `UpdateStore`/`UpdateNotifier` 编译通过；不新增破坏穷举 `UpdatePhase.when` 的公开 sealed 子类（若设计必须新增，需在审查中明确并在版本说明中标注兼容影响）。
6. **门禁与发布**：新增测试后全量门禁通过（含 lint、五模块 `publishToMavenLocal`、consumer smoke、全部脚本校验）；双轴审查通过；tag `v0.14.0` 后 GitHub Packages/Maven Central/JitPack 与文档站验证通过，版本与 README/CHANGELOG 同步。

### 里程碑

- [x] **M0 设计评审**：确认失败分类 allowlist、配置项名称/默认值/合法范围、状态与事件模型、重试持久化/代际规则、与暂停/强制/网络策略交互；[M0 设计](0.14.0_M0_DESIGN.md)已实现并通过 M4 双轴审查确认（Spec 阻塞项 R-GEN-05 恢复对账已修复复核）。
- [x] **M1 Core 重试策略与状态**：失败分类、退避策略、次数/时间持久化、Manager 状态机与 manual retry 兼容；core 确定性测试（含 0.14.0 配置/持久化及 `TC-CLASS/TC-POLICY/TC-RETRY/TC-GEN/TC-RESTORE-05/TC-PAUSE/TC-NET/TC-FORCE` 覆盖；当前 core 266 例）。
- [x] **M2 Android 调度/Worker/UI**：WorkManager `enqueueDelayed` 使用 `setInitialDelay` 持久化延迟、唯一工作 REPLACE、绑定目标/按 workId 取消；Worker 计量网络预检保持；`Downloading` 增加 `autoRetryNumber`/`nextRetryAtMillis` 可选字段，Compose 弹窗/行支持等待重试文案与进度无障碍描述；新增 Android 1 + Compose 3 例测试（`TC-SCHED-01`、`TC-UI-01`，`TC-WORKER-01` 既有回归），完整门禁含 R8 consumer smoke 通过。
- [x] **M3 冷启动立即暂停**：`UpdateManager.pendingPause` 缓冲冷启动首个 RUNNING 前的暂停动作，RUNNING 到达后以真实进度暂停、取消 Work、保存快照并通知；新下载/恢复/dismiss/切通道/终态清除缓冲。core 1 + Android 1 例回归（`TC-PAUSE-NOTIFY-01/02`），0.13.0 冷启动「继续」路径保持通过。
- [x] **M4 文档、门禁、审查与发布**：API_CONTRACT/ARCHITECTURE/INTEGRATION/SECURITY/TESTING/README/CHANGELOG/ROADMAP/skills 同步；完整门禁 502 例、双轴审查通过（阻塞项 `5698723` 修复）、tag `v0.14.0` 与 GitHub Release 发布；GitHub Packages 10 / Maven Central 25 / JitPack 15 个制品验证 200，文档站 v0.14.0。

### 0.14.0 进度记录

- **2027-01-01**：范围文档建立；创建开发分支 `feat/0.14.0-download-reliability`（基线 `main`/0.13.0，463 例）；目标“下载可靠性收口”，主线为跨任务自动重试/退避与通知栏冷启动立即暂停边界，限速上限展示列为 Should；Play/多 APK/运行时限速/增量更新等明确不在本版。待 M0 设计评审。
- **2027-01-01**：M0 设计草案 [0.14.0_M0_DESIGN.md](0.14.0_M0_DESIGN.md) 建立：登记失败分类/默认配置/UpdateStore 持久化、多代际规则、过期 download_retry 清理、暂停/网络策略/强制计数交互及 `TC-*` 计划测试索引（均标注未实现）；待 M0 评审确认。
- **2027-01-01**：实现持久化第一层：新增 `DownloadRetryState`、`UpdateStore.downloadRetryState()/saveDownloadRetryState()` 默认接口、`InMemoryUpdateStore` 内存实现、`SharedPrefsUpdateStore` `download_retry`（schema=1，单 key JSON、commit、损坏容错）；新增 core 1 + Android 2 例测试，当前分支单测 466 例通过（core 235 / Android 90 / Compose 99 / Gitea 21 / Gitee 21）；待剩余 M0 规则评审与实现。
- **2027-01-01**：实现下载自动重试配置与过期 `download_retry` 清理层：`ReleaseKiteConfig` 新增重试次数/基础退避/最大退避校验，`DownloadRetryPolicy` 提供 TTL/有效性/目标一致性判定，`UpdateManager` 在 Init、检查、下载/校验终态、暂停/恢复、切通道、dismiss、手动 retry 与历史失败回放等路径清理，SharedPrefs 清除损坏 key；新增 core 10 例（`TC-POLICY-01`、`TC-RESTORE-01..04`、`TC-CLEAN-01..04` 及后台检查用例），当前分支单测 476 例通过（core 245 / Android 90 / Compose 99 / Gitea 21 / Gitee 21）；自动重试调度、退避/代际与剩余交互测试待实现。
- **2027-01-01**：完成 M1 Core 重试策略与状态机：`DownloadRetryPolicy` 失败分类（Network/Timeout/5xx/408/425/429 等）、指数退避、±20% 抖动、限流 4×；`UpdateDownloadScheduler.enqueueDelayed` 兼容默认实现；`UpdateManager` 先持久化 `DownloadRetryState` 再延迟调度，按预算递增/耗尽、按剩余延迟与序号恢复、旧代际/重复 FAILED 隔离、延迟 WAITING 不启动看门狗、暂停/dismiss/继续/网络策略/强制计数交互；新增 core 19 例（`DownloadRetryPolicyTest` 5 + `AppUpdateManagerTest` 14），当前分支单测 495 例通过（core 264 / Android 90 / Compose 99 / Gitea 21 / Gitee 21）；Android WorkManager 持久化延迟调度与 UI 仍待 M2，M3 冷启动暂停待实现。
- **2027-01-01**：完成 M2 Android 调度/Worker/UI：`WorkManagerUpdateDownloadScheduler.enqueueDelayed` 使用 `setInitialDelay` 持久化延迟（负延迟归零），沿用唯一工作 `REPLACE`、target 绑定与按 workId/唯一工作取消；新 scheduler 实例可从绑定 prefs 恢复延迟任务目标；Worker 计量网络预检与固定失败码保持；`UpdatePhase.Downloading` 末尾新增可选 `autoRetryNumber`/`nextRetryAtMillis`（默认 0，不新增 sealed 子类），Compose 弹窗/设置行展示等待重试文案并更新进度条 `contentDescription`；新增 Android 1 + Compose 3 例测试（`TC-SCHED-01`、`TC-UI-01`，`TC-WORKER-01` 既有回归），当前分支单测 499 例通过（core 264 / Android 91 / Compose 102 / Gitea 21 / Gitee 21）；M3 冷启动暂停与 M4 发布验收待实现。
- **2027-01-01**：完成 M3 冷启动立即暂停：`UpdateManager` 增加 `pendingPause`，首个 `Downloading/RUNNING` 前收到通知栏暂停先缓冲；首个 `RUNNING` 到达后按真实进度执行暂停、取消 Work、持久化 `PausedDownload` 并发出暂停通知；新下载、恢复、dismiss、切通道、入队失败、看门狗/终态会清除缓冲，避免误暂停后续任务；`DownloadControlReceiver` 协议与 `exported=false` 不变。新增 core 1 + Android 1 例测试（`TC-PAUSE-NOTIFY-01/02`），当前分支单测 501 例通过（core 265 / Android 92 / Compose 102 / Gitea 21 / Gitee 21）；M4 文档、双轴审查与 0.14.0 发布验收待执行。
- **2027-01-01**：完成 0.14.0 双轴审查与修复：Standards 无硬性违规/无阻塞（修复损坏 `download_retry` key 清理改为同步 commit、ARCHITECTURE 文件表补齐、移除未使用参数/重复判断）；Spec 发现并修复 R-GEN-05 恢复对账缺口（新增 `UpdateDownloadScheduler.currentWorkState`/WorkManager 查询、Init 对 WAITING/RUNNING 接管、FAILED 仅在持久化 `workId` 匹配时结算，`workId` 在入队回调返回前同步 commit，未绑定/不匹配重排当前槽位；新增/扩展回归测试），复核通过。当前单测 502 例（core 266 / Android 92 / Compose 102 / Gitea 21 / Gitee 21）；待完整门禁、tag 与发布渠道验收。
- **2027-01-01**：发布 0.14.0：`VERSION_NAME=0.14.0`，合并 `main` 并打 tag `v0.14.0`（`1834191`）；创建 GitHub Release（非 draft/prerelease） https://github.com/IAmKings/ReleaseKite/releases/tag/v0.14.0；CI `53121280049` / Docs `53121279998` / Publish GitHub Packages `53121303350` / Maven Central `53121303354` 均 success；GitHub Packages 工作流内部回读 10 个制品 200（本机 gh token 无 read:packages，独立 HTTP 复读为 401）；Maven Central 五模块 25 个制品回读 200（deployment 已 PUBLISHED）；JitPack `ok`（commit `1834191`，五模块）15 个制品回读 200；文档站显示「当前版本 v0.14.0」。

## 0.13.0 通知栏控制与 Maven Central 发布接入（已发布）

**状态：0.13.0 已发布（2026-12-31）。通知栏暂停/恢复与 Maven Central 发布接入已完成；双轴审查通过（Standards 无硬性违规/无阻塞；Spec 复核通过，阻塞项已由 `327c33e` 修复）；完整本地门禁 463 例通过；tag `v0.13.0`、GitHub Release、Maven Central/GitHub Packages/JitPack 制品与文档站验证全部通过。**

- 通知栏控制：`UpdateNotifier` 增加默认 no-op 的 `notifyDownloadPaused`/`cancelDownloadPaused`；Manager 在暂停、恢复、清理快照、Init 恢复时驱动通知；进度通知 4201 带「暂停」，暂停通知 4206 带「继续」（PendingIntent requestCode 4207/4208/4209）；`DownloadControlReceiver` `exported=false`，只调用已初始化的全局 Manager，不解析配置/token。
- 测试：新增 7 例（core `AppUpdateManagerTest` 冷启动立即 resume 1 例；`AndroidUpdateNotifierTest` 3 例、`DownloadControlReceiverTest` 3 例），core 233→234、Android 82→88；总单测 463（core 234 / Android 88 / Compose 99 / Gitea 21 / Gitee 21）。
- Maven Central 构建：根 group/version 统一；`gradle/publishing.gradle.kts` 新增 Central 模式（sources/javadoc README 占位 JAR、GPG 内存签名、nmcp 插件）；根工程配置 nmcp 五模块聚合（`allowDuplicateProjectNames=true` 处理根工程 `ReleaseKite` 与模块 `releasekite` 大小写重名）。
- Maven Central 发布：新增 `.github/workflows/publish-maven-central.yml`、`scripts/publish-maven-central.sh`、`scripts/validate-maven-central-bundle.py` 与 `scripts/test-maven-central-workflow.py`（9 例）；staging 本地验证生成 5 模块聚合包，POM/模块依赖坐标为 `io.github.iamkings`，26 个签名校验通过；`maven-central` Environment 与四个 Secrets 已配置；USER_MANAGED 验证演练成功（首次运行因 nmcp `publishingTimeout` 冲突失败，修复后重新演练通过），两个 deployment `36a84447…`、`31fc5782…` 均已在 Central Portal 丢弃；0.13.0 随后随正式 Release 以 AUTOMATIC 模式发布到 Maven Central（25 个制品回读 200）。
- [x] 通知栏暂停/恢复 core/Android 实现与 6 例 Android 测试
- [x] Maven Central 构建/staging/签名/workflow/幂等校验脚本
- [x] 本地单测 463 例通过（core 234 / Android 88 / Compose 99 / Gitea 21 / Gitee 21）
- [x] 文档同步（API_CONTRACT/INTEGRATION/SECURITY/TESTING/README/CHANGELOG/skills/RELEASE_PIPELINE）
- [x] 完整本地发布门禁（463 例、lint、publishToMavenLocal、默认与 `io.github.iamkings` 覆盖 consumer smoke、全部脚本校验）
- [x] 外部配置：Central Portal `io.github.iamkings` 命名空间与 GPG 公钥已由维护者确认；`maven-central` 环境与四个 Secrets 名称已核对（值不输出）
- [x] 0.13.0 版本号/CHANGELOG/文档坐标切换
- [x] Maven Central USER_MANAGED 验证演练通过并丢弃两个 deployment（首次因 `publishingTimeout` 冲突失败，修复后重试成功；均未发布）
- [x] 0.13.0 双轴审查通过（Standards 无硬性违规/无阻塞；Spec 复核通过；冷启动文档阻塞已修复）
- [x] tag `v0.13.0`、GitHub Release 与各渠道制品验证

### 0.13.0 进度记录

- **2026-12-31**：**0.13.0 发布完成**：发布提交 `675d222 docs: 标记 0.13.0 双轴审查通过`；tag `v0.13.0` → `675d222`；GitHub Release https://github.com/IAmKings/ReleaseKite/releases/tag/v0.13.0（非 draft/prerelease）。CI `52972753140`、Docs `52972753233`、Packages `52973806916`、Maven Central `52973806901` 均 success（attempt 1）；GitHub Packages 10 个 0.13.0 制品回读 200；Maven Central deployment `4a9ddc2a-ad70-448a-813d-8c0009873626` AUTOMATIC 发布，五模块 25 个制品（pom/module/jar|aar/sources/javadoc）回读 200；JitPack `ok`（commit `675d222`，五模块），15 个制品回读 200；文档站显示「当前版本 v0.13.0」。
- **2026-12-31**：维护者已轮换 Central Portal Token、确认 `io.github.iamkings` 命名空间与 GPG 公钥上传，并创建 `maven-central` GitHub Environment；已核对四个 Secrets 名称齐全（`MAVEN_CENTRAL_USERNAME`/`MAVEN_CENTRAL_PASSWORD`/`MAVEN_GPG_PRIVATE_KEY`/`MAVEN_GPG_PASSPHRASE`，不输出值），本机 GPG 空口令签名失败确认私钥受口令保护。版本与文档/安装坐标切至 0.13.0，完整本地门禁通过（462 例）；已提交并推送 main。
- **2026-12-31**：USER_MANAGED 验证演练：首次运行 `52943282396` 上传 deployment `36a84447-de8d-4568-b43b-eb5a61ef4cf4` 后因 nmcp `publishingTimeout` 与 USER_MANAGED 冲突失败；修复 `76b4b7e` 后运行 `52943729924` 成功，上传 deployment `31fc5782-1761-4cf7-8cce-68d9f3bf35ec` 并通过 validation；两个 deployment 均已在 Central Portal 丢弃，Maven Central 上五个 0.13.0 POM 回读 404，尚未发布。
- **2026-12-31**：双轴审查发现冷启动通知动作先于异步 Init 执行导致首次「继续」失效；已为 Manager 增加 `initCompleted` 等待、补冷启动 core/Android 测试、validator 依赖 version 校验与 USER_MANAGED 测试，同步文档状态（`327c33e`，完整门禁 463 例通过）；复审通过：Standards 无硬性违规/无阻塞；Spec 复核通过、文档阻塞已解决。非阻塞边界：冷启动立即点「暂停」仍需 Manager 先观察到 RUNNING WorkState，留待后续优化。
- **2026-12-31**：通知栏暂停/继续实现完成：core `UpdateNotifier` 默认回调、Manager 状态联动、Android 进度通知暂停 Action/暂停通知 4206 与 `DownloadControlReceiver`（exported=false，显式 PendingIntent，不携带配置/token）；新增 Android 6 例（总单测 462：core 233 / Android 88 / Compose 99 / Gitea 21 / Gitee 21）。Maven Central 构建与 workflow 接入完成：根 group/version 统一、Central 模式 sources/javadoc/GPG 签名/nmcp 聚合、`publish-maven-central.yml`、`publish-maven-central.sh`、`validate-maven-central-bundle.py` 与 7 例 workflow 脚本测试。本地使用临时测试 GPG key（仅验证用，未写入仓库）成功生成 5 模块 staging bundle，验证 POM/模块依赖坐标为 `io.github.iamkings`、26 个 `.asc` 签名通过、bundle 校验通过；`io.github.iamkings` 坐标 consumer smoke 通过。完整本地门禁与 7 项脚本校验通过（默认 `VERSION_NAME=0.12.1`，0.13.0 尚未切换/发布）。中央 Portal 命名空间验证、Portal 用户 Token 与 GPG Secrets 尚未提供，未向 Maven Central 上传。

## 0.12.1 审查修复（已发布）

**状态：0.12.1 已发布（2026-12-30）；审查修复、共享 helper 重构、文档修正与 Gitee 4 例新测已完成，完整本地发布门禁通过（五模块 456 例：core 233 / Android 82 / Compose 99 / Gitea 21 / Gitee 21）；第二轮双轴审查通过（Standards 无硬性违规/无阻塞；Spec 复核通过，文档阻塞项已由 d14ab56 修复）；CI/Docs/Packages、GitHub Packages 10 个制品、JitPack 五模块 15 个制品与文档站验证通过。**

- 共享实现：core 新增 `internal/ReleaseSourceSupport.kt`，提供 `ReleaseSourceJson`、`ReleaseAssetSelector`、`ReleaseHttpReader` 与 `applyTrustedReleaseMetadata`；`GiteaUpdateSource` 与 `GiteeUpdateSource` 改用共享 helper，消除 JSON/资产选择/读取/元数据合并重复。
- 文档修正：`docs/API_CONTRACT.md` §4 Gitea 错误映射恢复为 `rateLimited=429 或 X-RateLimit-Remaining=0`；`skills/releasekite/references/api-usage.md` Gitee 改为 403/429 统一 `rateLimited=true`；ARCHITECTURE/skills/SafeHttpClient 残留“仅 Gitea”文案同步 Gitea/Gitee。
- 测试补强：Gitee 新增 4 例（access_token URL 编码、同 host 重定向剥离 token query、允许的外部 metadata host 不带 token、`/api/v5` baseUrl 归一化）；`GiteeUpdateSourceTest` 17→21，预期总数 456（core 233 / Android 82 / Compose 99 / Gitea 21 / Gitee 21）。
- [x] 共享 `ReleaseSourceSupport` 重构与 Gitea/Gitee 接入
- [x] Gitea/Gitee 错误映射与残留文案修正
- [x] Gitee 4 例新测与测试计数更新
- [x] 版本/CHANGELOG/文档坐标切 0.12.1
- [x] 0.12.1 完整本地发布门禁（456 例、五模块、lint、publishToMavenLocal、consumer smoke、脚本校验）通过
- [x] 0.12.1 第二轮双轴审查通过（Standards 无硬性违规/无阻塞；Spec 复核通过）
- [x] tag `v0.12.1`、GitHub Release 与制品验证

### 0.12.1 发布记录

- 版本：`0.12.1`（`VERSION_NAME=0.12.1`）；CHANGELOG `[0.12.1] - 2026-12-30`。
- 修复提交：`744de98 fix(gitee): 修复 0.12.0 审查发现并准备 0.12.1`；`d14ab56 docs: 修正 Gitee 引入版本与历史测试记录`。
- 发布提交：`79e28fa docs: 标记 0.12.1 第二轮审查通过`；tag `v0.12.1` → `79e28fa`；
  GitHub Release：https://github.com/IAmKings/ReleaseKite/releases/tag/v0.12.1（非 draft、非 prerelease）。
- 完整本地门禁通过：五模块 456 例（core 233 / Android 82 / Compose 99 / Gitea 21 / Gitee 21）、sample Debug/Release、
  库 Release + Gitea/Gitee JAR、lint Debug+Release、五模块 `publishToMavenLocal`、consumer smoke、5 项脚本校验。
- 第二轮双轴审查通过：Standards 无硬性违规/无阻塞；Spec 复核通过（Gitee 引入版本与历史测试记录文档阻塞项已在 `d14ab56` 修复）。
- CI `52727605990`、Docs site `52727605907`、Publish GitHub Packages `52727615868` 均 success（attempt 1）。
- GitHub Packages 10 个 0.12.1 制品（五个模块各 pom + jar/aar）回读 200。
- JitPack `v0.12.1` 构建状态 `ok`（commit `79e28fa`，modules 五模块：releasekite、releasekite-compose、releasekite-core、
  releasekite-source-gitea、releasekite-source-gitee）；五模块 pom/module/jar|aar 共 15 个制品回读 200。
- 文档站显示「当前版本 v0.12.1」。


## 0.12.0 Gitee 可选源模块（已发布）

**状态：0.12.0 已发布（2026-12-30）；`releasekite-source-gitee` 实现、五模块接线、公开 Gitee API/附件实测、17 例 Mock 测试、文档与 452 例测试门禁通过；模块级在线 E2E 因匿名 API 限额未完成并如实记录，私有 token 实测列为后续可选验证项。**

- 新模块：纯 JVM 可选模块 `releasekite-source-gitee`（不进入默认依赖图），`GiteeUpdateSource` 基于 Gitee API v5。
- API 行为：Stable 先 `releases/latest`，若响应 prerelease/draft 则回退 `releases?page=1&per_page=N&direction=desc` 取最高非预览 SemVer；Beta 从 desc 列表过滤 draft 后取含 prerelease 最高 SemVer（Selected prerelease 标记决定 BETA/STABLE）；附件走 `releases/{id}/attach_files?page=1&per_page=100`（仅第一页最多 100 个）。
- 校验与元数据：Gitee API 无 digest，优先未来可选 `digest`，否则回退同前缀 `.sha256` 附件（`requireChecksum` 默认 true → 无校验值为 `NoChecksum`）；`-update.json` 仅从受信 host（base host/官方 `foruda.gitee.com`/`downloadHostAllowlist`）拉取并合并，失败回退 100%/非强制。
- 鉴权与安全：公开仓库匿名；私有可选 `tokenProvider` 以 query `access_token=<urlencoded>` 仅附加到 API 与同 host metadata，重定向不保留，不落盘/日志/进入 `UpdateInfo`；provider 异常/空白/缺省按无 token；私有资产下载仍由宿主 `downloadScheduler` 负责。API/metadata 复用 `SafeHttpClient`（重定向/HTTPS/host 白名单/取消断连）。
- Gitee 特性适配：403/429 统一映射限流 `Http(code, rateLimited=true)`（实测匿名限额 403 无 `X-RateLimit` 头）；404→`NoRelease`；无 ETag/304；公开 API 实测匿名限流约 60 次/小时；附件 CDN 跳到 `foruda.gitee.com` 签名地址，内置下载需 `downloadHostAllowlist` 包含 `gitee.com` 与 `foruda.gitee.com`；实测 Range 返回 200 全量，多分片/断点续传自动回退单流。
- 发布/文档/测试：JitPack 根 `install`、GitHub Packages workflow、CI、consumer smoke、publish workflow 测试扩展为五模块；新增 `samples/gitee-source/README.md` 与 README/INTEGRATION §2.3/API_CONTRACT §5/ARCHITECTURE/SECURITY/TESTING/skills 同步；`GiteeUpdateSourceTest` 17 例，总计 **452 例**（core 233 / Android 82 / Compose 99 / Gitea 21 / Gitee 17）。
- 验证：公开 Gitee 仓库裸 API/附件/匿名下载实测记录见 `docs/TESTING.md` §4.3.2；模块级在线 E2E 因匿名 API 限额（403）未完成，私有仓库 token 实测需宿主凭据，均作为 ROADMAP 可选验证项，不阻塞公开实现与 17 例契约测试。
- [x] `releasekite-source-gitee` 实现与 17 例 Mock HTTPS 测试
- [x] 五模块构建/发布/CI/consumer smoke 接入
- [x] README/INTEGRATION/API/ARCHITECTURE/SECURITY/TESTING/skills/CHANGELOG 同步
- [x] 公开 Gitee API/附件/下载链路实测
- [x] 0.12.0 完整本地发布门禁（五模块 452 例、sample Debug/Release、三模块 Release + Gitea/Gitee JAR、lint Debug+Release、五模块 publishToMavenLocal、consumer smoke、5 个 Python/工具校验）通过
- [x] tag `v0.12.0`、GitHub Release 与制品验证

### 0.12.0 发布记录

- 版本：`0.12.0`（`VERSION_NAME=0.12.0`）；CHANGELOG `[0.12.0] - 2026-12-30`。
- 发布提交：`6ea017f chore(release): 发布 0.12.0`；tag `v0.12.0` → `6ea017f`；
  GitHub Release：https://github.com/IAmKings/ReleaseKite/releases/tag/v0.12.0（非 draft、非 prerelease）。
- 完整本地门禁通过：五模块 452 例（core 233 / Android 82 / Compose 99 / Gitea 21 / Gitee 17）、sample Debug/Release、
  三模块 Release + `releasekite-source-gitea:jar` + `releasekite-source-gitee:jar`、lint Debug+Release、五模块
  `publishToMavenLocal`、consumer smoke、5 个 Python/工具校验。
- 独立审查无阻塞；3 项非阻塞问题（Gitee 旧“无内置模块”文案、metadata 坏 JSON 回退测试未实际执行、真实公开端到端验证占位）已闭环：最后一个改为如实记录公开裸 API/附件探测与模块级在线 E2E 受匿名限额（403）阻塞。
- CI `52718027684`、Docs site `52718027760`、Publish GitHub Packages `52718037733` 均 success（attempt 1）。
- GitHub Packages 10 个 0.12.0 制品（五个模块各 pom + jar/aar）回读 200。
- JitPack `v0.12.0` 构建状态 `ok`（commit `6ea017f`，modules 五模块：releasekite、releasekite-compose、releasekite-core、
  releasekite-source-gitea、releasekite-source-gitee）；五模块 pom/module/jar|aar 共 15 个制品回读 200。
- 文档站已显示「当前版本 v0.12.0」。

## 0.11.1 权限诊断与 README 精简（已发布）

**状态：0.11.1 已发布（2026-12-30）；权限缺失安全降级与警告日志、README 精简、权限清单/策略发布约定、文档与测试完成；435 例测试、完整本地发布门禁与制品验证通过。**

- 权限与诊断：`AndroidUpdateNotifier` 在缺少/拒绝 `POST_NOTIFICATIONS` 或系统通知关闭时静默跳过通知并输出 `ReleaseKite` 警告；创建渠道/发送通知失败记录异常。`AndroidUpdateInstaller` 在未授权“安装未知应用”/缺少 `REQUEST_INSTALL_PACKAGES` 时返回 `NeedInstallPermission`/`PermissionRequired`、不崩溃并输出权限警告，安装器/设置页异常也记录日志。`ReleaseKiteDownloadWorker` 的 `networkStatus` 对 `ACCESS_NETWORK_STATE` 读取异常按“可联网、计量网络”保守降级并输出警告；FGS 启动失败日志包含 `FOREGROUND_SERVICE`/`FOREGROUND_SERVICE_DATA_SYNC` 提示；未分类下载异常与检查失败日志包含 `INTERNET` 诊断提示。
- README：删除 0.5.0–0.11.0 历史更新正文（完整历史在 CHANGELOG/ROADMAP），新增权限清单与缺失行为/日志诊断表、Beta/灰度/强制/缓存/失败逃生阈值与 Release 命名约束（tag/versionName/versionCode、APK/.sha256/-update.json、prerelease 标记与策略关系），保留快速接入与文档索引。
- 文档与测试：INTEGRATION §5.6 权限诊断、SECURITY 权限降级边界、RELEASE_PIPELINE 命名/强制失败计数修正（重试不归零；新检查成功/进程重启清零）、TESTING 435 例；Android 新增 3 例权限日志断言；skills 同步。
- [x] 权限缺失安全降级 + `ReleaseKite` 警告日志 + 测试
- [x] README 精简与权限/策略/发布命名约定
- [x] INTEGRATION/SECURITY/RELEASE_PIPELINE/TESTING/skills/docs site/CHANGELOG 同步
- [x] 0.11.1 完整本地发布门禁（四模块 435 例、sample Debug/Release、三模块 Release + gitea jar、lint Debug+Release、四模块 publishToMavenLocal、consumer smoke、5 个 Python/工具校验）通过
- [x] tag `v0.11.1`、GitHub Release 与制品验证

### 0.11.1 发布记录

- 版本：`0.11.1`（`VERSION_NAME=0.11.1`）；CHANGELOG `[0.11.1] - 2026-12-30`。
- 发布提交：`194ff14 chore(release): 发布 0.11.1`；tag `v0.11.1` → `194ff14`；
  GitHub Release：https://github.com/IAmKings/ReleaseKite/releases/tag/v0.11.1（非 draft、非 prerelease）。
- 完整本地门禁通过：四模块 435 例（core 233 / Android 82 / Compose 99 / Gitea 21）、sample Debug/Release、
  三模块 Release + `releasekite-source-gitea:jar`、lint Debug+Release、四模块 publishToMavenLocal、consumer smoke、
  5 个 Python/工具校验；R8 seeds 保留 Download/PeriodicCheck Worker 与 FileProvider。
- 权限诊断与 README 精简：新增权限清单/缺失行为/日志诊断、更新策略与发布命名约定；README 由 333 行精简为 246 行；
  Android 新增 3 例权限缺失降级与日志断言。
- CI `52673689746`、Docs site `52673689618`、Publish GitHub Packages `52673695091` 均 success（attempt 1）。
- GitHub Packages 8 个 0.11.1 制品（四个模块各 pom + jar/aar）回读 200。
- JitPack `v0.11.1` 构建状态 `ok`（commit `194ff14`，modules 四模块：releasekite、releasekite-compose、
  releasekite-core、releasekite-source-gitea）；四模块 pom/module/jar|aar 共 12 个制品回读 200。
- 文档站已显示「当前版本 v0.11.1」。

## 0.11.0 后台周期检查（已发布）

**状态：0.11.0 已发布（2026-12-30）；核心与 Android 实现、周期 Worker/通知/约束、文档与自动化测试完成；独立审查无阻塞且 4 项非阻塞问题已闭环；432 例测试、完整本地发布门禁与制品验证通过。**

- Core：新增 `BackgroundCheckResult` 与 `UpdateManager.checkForUpdateInBackground()`；autoCheck 关闭/前台/下载·校验·待安装·暂停快照/待安装记录时跳过；成功/失败沿用现有缓存/节流语义（强制优先，dismissed/灰度不通知）；后台非 busy 时同步可展示 UI phase 与缓存（不发 `UpdateEvent`），不打断下载/安装；后台结果携带 channel/taskId，通道切换或前台/手动检查启动后丢弃旧结果且无副作用。
- Android：新增 `ReleaseKite.schedulePeriodicCheck(context, intervalMinutes, unmeteredOnly = true)` / `cancelPeriodicCheck(context)`；WorkManager 唯一周期任务 `releasekite-periodic-check`（≥15 分钟、默认 `UNMETERED` + batteryNotLow，可切 `CONNECTED`）；`ReleaseKitePeriodicCheckWorker` 复用全局 manager 与自定义源/store；发现新版本发通知（ID 4204，点击只打开宿主、不带安装 extra），`UpToDate/Dismissed/RolloutPending/NoRelease/Skipped` 取消提醒；Manager 在 dismiss/关闭自动检查/切通道/前台检查完成/开始下载时清理 4204；R8 consumer rules 与 consumer smoke 校验新增 Worker。
- 测试：新增 core 16 例 + Android 9 例（调度前置/最小间隔/约束/更新/取消、Worker 通知/取消/跳过/未初始化、通知文案、通道/前台竞态丢弃旧结果、普通失败保留缓存/phase、通知清理）；总数 **432**（core 233 / Android 79 / Compose 99 / Gitea 21）。
- 文档：README/docs site/INTEGRATION/API/ARCHITECTURE/SECURITY/TESTING/skills 同步；修复 ROADMAP 0.10.0 重复标题。
- [x] Core 后台检查 + 测试
- [x] Android 调度/Worker/通知 + 测试
- [x] R8 keep 规则与 consumer smoke 校验
- [x] 文档/技能同步与版本/CHANGELOG/坐标切换
- [x] 独立审查非阻塞项闭环（后台结果 channel/taskId 代际校验、通知清理、文档口径、测试断言/失败缓存覆盖）
- [x] 0.11.0 完整本地发布门禁（四模块 432 例、sample Debug/Release、三模块 Release + gitea jar、lint Debug+Release、四模块 publishToMavenLocal、consumer smoke、5 个 Python/工具校验）通过
- [x] tag `v0.11.0`、GitHub Release 与制品验证

### 0.11.0 发布记录

- 版本：`0.11.0`（`VERSION_NAME=0.11.0`）；CHANGELOG `[0.11.0] - 2026-12-30`。
- 发布提交：`e6edd0a chore(release): 发布 0.11.0`；tag `v0.11.0` → `e6edd0a`；
  GitHub Release：https://github.com/IAmKings/ReleaseKite/releases/tag/v0.11.0（非 draft、非 prerelease）。
- 完整本地门禁通过：四模块 432 例（core 233 / Android 79 / Compose 99 / Gitea 21）、sample Debug/Release、
  三模块 Release + `releasekite-source-gitea:jar`、lint Debug+Release、四模块 publishToMavenLocal、consumer smoke、
  5 个 Python/工具校验；R8 seeds 保留 Download/PeriodicCheck Worker 与 FileProvider。
- 独立审查无阻塞；4 项非阻塞问题（后台结果 channel/taskId 代际竞态、通知生命周期不完整、文档口径/常量遗漏、
  测试断言/失败缓存覆盖）均修复并重跑门禁。
- CI `52616840445`、Docs site `52616840386`、Publish GitHub Packages `52616849825` 均 success（attempt 1）。
- GitHub Packages 8 个 0.11.0 制品（四个模块各 pom + jar/aar）回读 200。
- JitPack `v0.11.0` 构建状态 `ok`（commit `e6edd0a`，modules 四模块：releasekite、releasekite-compose、
  releasekite-core、releasekite-source-gitea）；四模块 pom/module/jar|aar 共 12 个制品回读 200。
- 文档站已显示「当前版本 v0.11.0」。

## 0.10.1 审查修复（已发布）

**状态：0.10.1 已发布（2026-12-30）；0.10.0 二次审查发现的问题已修复，二次两轴审查通过（无阻塞），407 例测试、完整发布门禁与制品验证通过。**

- 网络架构：`GiteaUpdateSource` API/metadata 请求复用 core `SafeHttpClient`（统一重定向/HTTPS/host 白名单），新增 `SafeHttpClient.readBody`，在连接、响应头、响应体阶段取消/超时立即 `disconnect`；删除自建 HTTP 循环与重复 body 读取。
- 行为修复：`tokenProvider` 抛异常/空白/未提供按无 token 处理；Beta 列表非 draft 候选 `tag_name` 全部不可解析改映射 `Parse`（部分非法仍取最高合法）；Stable 明确拒绝 draft/prerelease；文档统一“Beta 含 prerelease 取最高、Stable 拒绝 prerelease/draft、draft 始终忽略”。
- 测试与基础设施：Gitea 测试 6→21 例（新增 token 三态、限流/错误映射、Parse/NoRelease、重定向越界、metadata host 拒绝/回退/外部 host 去 token、缺 APK、慢响应头/慢 body 取消断连）；Mock HTTPS 测试基础设施迁至 core `testFixtures`；总测试数 **407**（core 217 / Android 70 / Compose 99 / Gitea 21）。
- 真实 Gitea 验证：本机真实 Gitea 1.24.6 HTTPS 实例（公开 `rkadmin/rk-e2e-public`、私有 `rkadmin/rk-e2e-private`）验证匿名/`Authorization: token` 的 stable/beta 发现、`.sha256` 回退、`-update.json` 合并（rollout 35/minSupported 1.0.0）、私有仓库无 token→`NoRelease`、附件公开 200/私有 token 200/无 token 404；记录见 `docs/TESTING.md` R-15 与 §4.3.1；自签证书与本地凭据未提交。
- 同步遗漏：`docs/ARCHITECTURE.md` 边界/已知边界、CI 注释与步骤名、`docs/TESTING.md` 测试分层、`skills/releasekite/references/maintainer.md` 四模块发布命令，以及 README/docs site/INTEGRATION/API/samples/skills 四模块与术语口径。
- [x] 代码/测试修复与四模块文档同步
- 二次两轴审查（固定基准 `v0.9.1`）：Standards 与 Spec 均通过、无阻塞；非阻塞偏差（README/docs site 的 407 例归属与 `gradle.properties` 三模块注释）已修正。
- [x] 真实 Gitea 公开/私有端到端验证
- [x] 二次两轴审查通过
- [x] 0.10.1 完整本地发布门禁（四模块 407 例、sample Debug/Release、三模块 Release + gitea jar、lint Debug+Release、四模块 publishToMavenLocal、consumer smoke、5 个 Python/工具校验）通过
- [x] tag `v0.10.1`、GitHub Release 与制品验证

### 0.10.1 发布记录

- 版本：`0.10.1`（`VERSION_NAME=0.10.1`）；CHANGELOG `[0.10.1] - 2026-12-30`。
- 发布提交：`c80f3da chore(release): 发布 0.10.1`；tag `v0.10.1` → `c80f3da`；
  GitHub Release：https://github.com/IAmKings/ReleaseKite/releases/tag/v0.10.1（非 draft、非 prerelease）。
- 本地完整门禁通过：四模块 407 例（core 217 / Android 70 / Compose 99 / Gitea 21）、sample Debug/Release、
  三模块 Release + `releasekite-source-gitea:jar`、lint Debug+Release、四模块 publishToMavenLocal、consumer smoke、
  5 个 Python/工具校验。
- 二次 Standards/Spec 两轴审查（固定基准 `v0.9.1`）均通过、无阻塞；真实 Gitea 1.24.6 公开/私有端到端验证记录见
  `docs/TESTING.md` §4.3.1。
- CI `52602646801`、Docs site `52602646702`、Publish GitHub Packages `52602668784` 均 success（attempt 1）。
- GitHub Packages 8 个 0.10.1 制品（四个模块各 pom + jar/aar）回读 200。
- JitPack `v0.10.1` 构建状态 `ok`（commit `c80f3da`，modules 四模块：releasekite、releasekite-compose、
  releasekite-core、releasekite-source-gitea）；四模块 pom/module/jar|aar 共 12 个制品回读 200。
- 文档站已显示「当前版本 v0.10.1」。

## 0.10.0 Gitea 可选源模块（已发布）

**状态：0.10.0 已发布（2026-12-30）；Gitea 可选源模块与四模块发布接线完成，392 例测试、完整发布门禁与制品验证通过。**

- 新增纯 JVM 可选模块 `releasekite-source-gitea`（不进入默认 core/依赖图）：`GiteaUpdateSource` 支持
  Gitea API v1 `releases/latest`（Stable）与 `releases?limit=N`（Beta 最高 SemVer、过滤 draft）、可选
  `tokenProvider`（`Authorization: token` 仅首跳、重定向剥离、不落盘/日志）、Attachment
  `digest`/`.sha256` 校验与受信 host `-update.json` 合并（失败回退默认策略）。
- 发布/接入：`settings.gradle.kts`、根 `install`、`gradle/publishing.gradle.kts`、GitHub Packages workflow、
  CI、consumer smoke 扩到四模块；新增 `samples/gitea-source/README.md`；INTEGRATION/API/ARCHITECTURE/
  SECURITY/TESTING/README/docs site/skills 同步。
- 测试：新增 `GiteaUpdateSourceTest` 6 例（Mock HTTPS：stable/beta、SemVer/draft、token 重定向剥离、
  digest/`.sha256`、metadata 合并、错误映射）；测试总数 392（core 217 / Android 70 / Compose 99 / Gitea 6）。
- 完整本地发布门禁通过：四模块 392 例（core 217 / Android 70 / Compose 99 / Gitea 6）、sample Debug/Release、三模块 Release、gitea jar、lint Debug+Release、四模块 publishToMavenLocal、consumer smoke、5 个 Python/工具校验。
- [x] Gitea 可选模块与 6 例测试
- [x] 四模块发布/CI/consumer smoke 接入
- [x] Gitea 接入示例与文档/skills/ROADMAP 同步
- [x] 0.10.0 完整本地发布门禁（392 例）通过
- [x] tag `v0.10.0`、GitHub Release 与制品验证

### 0.10.0 发布记录

- 版本：`0.10.0`（`VERSION_NAME=0.10.0`）；CHANGELOG `[0.10.0] - 2026-12-30`。
- 发布提交：`edf66d8 chore(release): 发布 0.10.0`；tag `v0.10.0` → `edf66d8`；
  GitHub Release：https://github.com/IAmKings/ReleaseKite/releases/tag/v0.10.0（非 draft、非 prerelease）。
- 本地完整门禁通过：四模块 392 例（core 217 / Android 70 / Compose 99 / Gitea 6）、sample Debug/Release、
  三模块 Release + `releasekite-source-gitea:jar`、lint Debug+Release、四模块 publishToMavenLocal、consumer smoke、
  5 个 Python/工具校验。
- CI `52588721663`、Docs site `52588721635`、Publish GitHub Packages `52588734045` 均 success（attempt 1）。
- GitHub Packages 8 个 0.10.0 制品（四个模块各 pom + jar/aar）回读 200。
- JitPack `v0.10.0` 构建状态 `ok`（commit `edf66d8`，modules 四模块：releasekite、releasekite-compose、
  releasekite-core、releasekite-source-gitea）；四模块 pom/module/jar|aar 共 12 个制品回读 200。
- 文档站已显示「当前版本 v0.10.0」。

## 0.9.1 审查修复与工具更新（已发布）

## 0.9.0 下载源扩展与网络策略（已发布）

**状态：0.9.0 已发布（2026-12-29）；功能与测试完成，382 例测试、完整发布门禁与制品验证通过。**

- **自定义/私有更新源**：`ReleaseKiteConfig.downloadHostAllowlist` 非空进入自定义源下载模式，内置
  Worker/下载器仅允许显式列出的 HTTPS host（路径不限 GitHub release 布局、禁用内置镜像）；公共/预签名
  URL 源可直接通过 `ReleaseKite.initialize(..., updateSource = ...)` 使用。`HttpUpdateDownloader` 新增
  `allowedDownloadHosts`/`requestHeadersProvider`（请求头仅每次尝试首跳发送、重定向剥离）；私有鉴权源
  通过 `ReleaseKite.initialize(..., downloadScheduler = ...)` 注入自定义调度器/Worker，无需手动装配
  `UpdateManager`；默认 GitHub 安全边界与镜像策略不变。
- **下载网络策略**：`ReleaseKiteConfig.downloadNetworkPolicy`（`ANY` 默认/`UNMETERED_ONLY`）经
  `DownloadRequest`/Worker `network_policy` 透传；Worker 在计量网络预检阶段拦截且不启动 FGS/不写下载
  字节；`UpdatePhase.DownloadFailed.networkPolicyBlocked` 与 `DownloadWorkState.networkPolicyBlocked` 透传（不新增
  sealed 子类、不计入强制更新失败逃生次数）；Compose 弹窗/设置行补齐中英文 Wi‑Fi 提示。
- **测试与文档**：自动化测试 382 例（core 215 / Android 68 / Compose 99）；`TESTING.md` 增加 R-13/R-14；
  README/API_CONTRACT/ARCHITECTURE/INTEGRATION/文档站/skills 同步。

### 0.9.0 检查清单

- [x] `ReleaseKiteConfig.downloadHostAllowlist` + 内置下载器自定义 host 白名单（公共/预签名源）
- [x] `HttpUpdateDownloader` `allowedDownloadHosts`/`requestHeadersProvider`（首跳鉴权头、重定向剥离）
- [x] `ReleaseKite.initialize(..., downloadScheduler = ...)` 注入与 Worker 契约透传
- [x] `downloadNetworkPolicy` ANY/UNMETERED_ONLY、Worker 拦截、`networkPolicyBlocked` 状态与 Compose 文案
- [x] 自动化测试 382 例（core 215 / Android 68 / Compose 99）
- [x] README/CHANGELOG/API/ARCH/INTEGRATION/TESTING/文档站/skills 同步
- [x] 完整本地发布门禁（382 例 + sample Debug / 三模块 Release / lint / publishToMavenLocal / consumer smoke / 4 个 Python 校验）
- [x] tag `v0.9.0`、GitHub Release 与制品验证

### 0.9.0 发布记录

- 版本：`0.9.0`（`VERSION_NAME=0.9.0`）；CHANGELOG `[0.9.0] - 2026-12-29`。
- 发布提交：`fd9d1c6 chore(release): 发布 0.9.0`；tag `v0.9.0` → `fd9d1c6`；
  GitHub Release：https://github.com/IAmKings/ReleaseKite/releases/tag/v0.9.0（非 draft、非 prerelease）。
- 本地完整门禁通过：三模块 382 例（core 215 / Android 68 / Compose 99）、sample Debug、三模块 Release、
  lint Debug+Release、publishToMavenLocal、consumer smoke、4 个 python 校验。
- CI `52552202448`、Docs site `52552202333`、Publish GitHub Packages `52552226290` 均 success（attempt 1）。
- GitHub Packages 6 个 0.9.0 制品（releasekite-core pom/jar、releasekite pom/aar、releasekite-compose pom/aar）回读 200。
- JitPack `v0.9.0` 构建状态 `ok`（commit `fd9d1c6`，modules 三模块）；三模块 pom/module/jar|aar 共 9 个制品回读 200。
- 文档站已显示「当前版本 v0.9.0」。

## 后续候选评估项（0.9.0 之后）

> 本表汇总前期评估中尚未实施的项；不代表已承诺版本，进入版本前需单独立项/设计/验证。
> 自定义/私有源与下载网络策略已在 0.9.0 交付，见上方章节。

| 项 | 优先级 | 状态/决策 | 说明与验收方向 |
|---|---|---|---|
| 自定义源接入示例、校验工具、skill 同步 | P1 | **已完成（2026-12-30）** | 新增 `samples/custom-source/`（公共/预签名源示例、鉴权源指引、示例 JSON）与 `scripts/validate-custom-source.py`（manifest/APK/update.json 校验）；同步 `skills/releasekite/references/integration.md`；不改变库 API/版本 |
| Gitea 可选源模块 `releasekite-source-gitea` | P1（自托管/国内替代优先） | **已交付（0.10.0）** | 独立可选模块 `GiteaUpdateSource`：可配置 base URL、owner/repo、token；复用 0.9.0 host allowlist/鉴权下载能力；不进入默认 core；见 0.10.0 章节 |
| Gitee 可选源模块 `releasekite-source-gitee` | P2（视国内用户需求） | **已交付（0.12.0，公开匿名；私有 token 可选验证）** | 独立可选模块 `GiteeUpdateSource`（Gitee API v5）：公开 Release/附件匿名；latest prerelease 回退、Beta desc 最高 SemVer、`attach_files`、无 digest 回退 `.sha256`、可选 query `access_token`；附件 CDN `foruda.gitee.com` 需加入下载 allowlist，Range 不保证 |
| Play In-App Updates 可选适配器 | P1（若服务 Google Play）；当前侧载定位为边界 | 待立项 | 独立可选模块/适配器（Play Core 不进入 core）；当前仍按 SECURITY 指引由宿主接入 Play 流程或注入 `UpdateInstaller` |
| 周期检查/推送触发 | P2 | 周期检查已交付（0.11.0）；推送触发待评估 | 周期 Worker、通知与省电策略已交付；服务端/厂商推送触发需独立架构评估 |
| 跨任务自动重试/退避 | P1 | **0.14.0 主线（版本已就绪，待发布）** | 单次任务内有线路重试与镜像回退；跨任务失败目前需用户手动重试；按有限次数+指数退避+可恢复失败分类实现，尊重暂停/网络策略/强制失败计数；见 0.14.0 章节 |
| 增量/差分更新 | P3 / 已知边界 | 暂不做 | APK v2/v3 签名覆盖整文件，应用内无 release 私钥无法重签补丁；需单独协议与签名方案评估 |
| 多 APK/ABI/App Bundle 选择 | P2 / 已知边界 | 待评估 | 当前单 universal APK；若对标商店级分发需单独立项 |
| 通知栏暂停/恢复动作 | P1 | 已交付（0.13.0）；冷启动立即「暂停」边界列入 0.14.0 | 进度通知「暂停」/暂停通知「继续」经 `exported=false` Receiver 调用既有状态机；冷启动「继续」等待 Init 恢复；0.14.0 修复首个 WorkState 前立即暂停的缓冲/等待 |
| 运行时调整限速/显示当前限速 | P2 | 0.8.0 Should 未做；0.14.0 仅考虑限速上限展示（Should） | 运行时更新令牌桶/重建 Work 仍独立评估；0.14.0 可仅展示配置限速上限 |
| Maven Central 发布 | P1（发行渠道） | 已交付（0.13.0） | 五模块 `io.github.iamkings` 发布构建（sources/javadoc/GPG 签名/nmcp）、独立 workflow、bundle 校验与幂等脚本已完成；0.13.0 已 AUTOMATIC 发布并回读 25 个制品 200 |
| 更多 UI 语言 | P3 | 候选 | 当前英文 + 简体中文 |

## 0.9.1 审查修复与工具更新（已发布）

**状态：0.9.1 已发布（2026-12-30）；审查修复与工具更新完成，386 例测试、完整发布门禁与制品验证通过。**

- 工具与文档：新增 `samples/custom-source/`（公共/预签名源示例、`JsonUpdateSource.kt`、可编译鉴权调度器/Worker 骨架 `sample/.../CustomSourceAuthExample.kt`、示例 manifest 与 README）与 `scripts/validate-custom-source.py`（带 4 例工具测试并接入 CI）；`skills/releasekite` 同步 0.9.0 自定义源能力；`ROADMAP` 新增后续候选评估项表。
- 文档同步：`docs/SECURITY.md`、`docs/ARCHITECTURE.md` §12、`skills/releasekite/SKILL.md` 补充 0.9.0 自定义/私有源安全边界与默认 GitHub 匿名 API 定位。
- 示例修正：`samples/custom-source/README.md` 修正自定义源不消费 `metadataAssetSuffix`/`metaUrl` 的说明；`release.example.json` 的 `metaUrl` 设为 null；`JsonUpdateSource.kt` 修正 Beta 通道允许 stable 版本参与、坏 JSON 映射 `UpdateFailure.Parse`；新增可编译的鉴权调度器/Worker 骨架 `sample/.../CustomSourceAuthExample.kt`；README 将 0.9.0 发布后工具更新移至未发布章节。
- 测试补齐：新增 `ReleaseKiteDownloadWorkerCustomSourceTest`（Worker 计量网络策略拦截、自定义 host 白名单接线）；新增下载器重定向到白名单外 host 拒绝、自定义源模式不使用内置镜像测试；测试总数 386（core 217 / Android 70 / Compose 99）。
- 结构收敛：host 校验/归一化收拢为 `isValidDownloadHost`/`normalizeDownloadHosts`（Worker 契约过滤规则同步）；`effectiveMirrorPrefixes` 去重。
- [x] 完整本地发布门禁（386 例、sample Debug/Release、三模块 Release、lint Debug+Release、publishToMavenLocal、consumer smoke、5 个 Python/工具校验）通过
- [x] tag `v0.9.1`、GitHub Release 与制品验证

### 0.9.1 发布记录

- 版本：`0.9.1`（`VERSION_NAME=0.9.1`）；CHANGELOG `[0.9.1] - 2026-12-30`。
- 发布提交：`334a5b4 chore(release): 发布 0.9.1`；tag `v0.9.1` → `334a5b4`；
  GitHub Release：https://github.com/IAmKings/ReleaseKite/releases/tag/v0.9.1（非 draft、非 prerelease）。
- 本地完整门禁通过：三模块 386 例（core 217 / Android 70 / Compose 99）、sample Debug、三模块 Release、
  lint Debug+Release、publishToMavenLocal、consumer smoke、5 个 Python/工具校验。
- CI `52578838655`、Docs site `52578838704`、Publish GitHub Packages `52578848232` 均 success（attempt 1）。
- GitHub Packages 6 个 0.9.1 制品（releasekite-core pom/jar、releasekite pom/aar、releasekite-compose pom/aar）回读 200。
- JitPack `v0.9.1` 构建状态 `ok`（commit `334a5b4`，modules 三模块）；三模块 pom/module/jar|aar 共 9 个制品回读 200。
- 文档站已显示「当前版本 v0.9.1」。

## 0.8.2 复审修复（已发布）

**状态：0.8.2 已发布（2026-12-29）；兼容性与文档修复完成，二次两轴审查通过，371 例测试、完整发布门禁与制品验证通过。**

- **暂停快照兼容**：`SharedPrefsUpdateStore.pausedDownload()` 同时读取 0.8.0 扁平 JSON 与 0.8.1+ 嵌套
  `info` JSON；修复 0.8.1 只读嵌套格式导致 0.8.0 暂停态升级后静默丢失、`.part` 变孤儿的问题；新增两条
  迁移回归测试（0.8.0 扁平旧快照、0.8.1 无 `pausedAtMillis` 嵌套快照）。
- **公开 API 兼容**：恢复 `PausedDownload(info, downloadedBytes, totalBytes, pausedAtMillis = 0L)` 末尾
  默认参数，兼容 0.8.0 的命名参数/位置调用；`snapshotFromDownloading` 写入 `pausedAtMillis = clock()`，
  持久化往返保留该字段。
- **共享编解码落地**：`UpdateInfoJsonCodec` 改为 `JsonObject` 进出并同时驱动 `paused_download` 与
  `cached_*` 字段，消除 `cachedInfo`/`cachedEditor` 手写字段映射；缓存持久化键名保持既有布局。
- **清理单一来源**：`cleanupOldDownloadCache` 只读 Manager `pausedDownload` 字段；构造期同步种子化暂停
  快照，避免 `onAppEntered` 早于异步 `Init` 时误删暂停文件。
- **文档/发布说明修正**：`SECURITY.md`/`INTEGRATION.md` 补齐 `paused_download` 与 7 天清理说明；
  README/ROADMAP/INTEGRATION/ReleaseKiteConfig KDoc 残留限速表述统一为「长期平均不超过上限（桶容量
  1 秒配额，允许首秒突发）」；虚拟时钟吞吐测试速率更正为 262,144 B/s（256 KiB/s）；修正 0.8.0 M4
  「待 tag v0.8.0」与发布记录矛盾；GitHub v0.8.1 Release notes 更正吞吐与兼容性描述。
- 完整本地发布门禁通过：三模块 371 例（core 210 / Android 66 / Compose 95）、sample Debug、三模块 Release、lint Debug+Release、publishToMavenLocal、consumer smoke、4 个 Python 校验；二次两轴审查通过（无阻塞；非阻塞项已闭合）。

### 0.8.2 复审修复检查清单

- [x] 暂停快照兼容读取 0.8.0 扁平格式与 0.8.1 嵌套格式 + 2 条迁移回归测试
- [x] 恢复 `PausedDownload.pausedAtMillis` 末尾默认参数并随快照往返
- [x] `UpdateInfoJsonCodec` 同时驱动 `cached_*` 字段与 `paused_download` 编解码
- [x] `cleanupOldDownloadCache` 只读 Manager 暂停快照（构造期同步种子化）
- [x] 文档/限速口径/发布记录与虚拟时钟测试速率修正
- [x] 完整本地门禁（371 例 + sample Debug / 三模块 Release / lint / consumer smoke / 4 个 Python 校验）
- [x] 二次两轴审查通过（无阻塞；非阻塞项已闭合）并提交代码
- [x] 完整发布门禁、tag `v0.8.2`、GitHub Release 与制品验证

### 0.8.2 发布记录

- 版本：`0.8.2`（`VERSION_NAME=0.8.2`）；CHANGELOG `[0.8.2] - 2026-12-29`。
- 发布提交：`cd4a2a9 chore(release): 发布 0.8.2`；tag `v0.8.2` → `cd4a2a9`；
  GitHub Release：https://github.com/IAmKings/ReleaseKite/releases/tag/v0.8.2（非 draft、非 prerelease）。
- 修复提交：`3065ed7 fix(core): 修复 0.8.1 二次复审发现的问题`（二次两轴审查通过）。
- 本地完整门禁通过：三模块 371 例（core 210 / Android 66 / Compose 95）、sample Debug、三模块 Release、
  lint Debug+Release、publishToMavenLocal、consumer smoke、4 个 python 校验。
- CI `52532510827`、Docs site `52532510825`、Publish GitHub Packages `52532521170` 均 success（attempt 1）。
- GitHub Packages 6 个 0.8.2 制品（releasekite-core pom/jar、releasekite pom/aar、releasekite-compose pom/aar）回读 200。
- JitPack `v0.8.2` 构建状态 `ok`（commit `cd4a2a9`，modules 三模块）；三模块 pom/module/jar|aar 共 9 个制品回读 200。
- 文档站已显示「当前版本 v0.8.2」。

## 0.8.1 复审修复（已发布）

**状态：0.8.1 已发布（2026-12-29）；0.8.0 复审修复与 369 例测试、完整发布门禁、制品验证记录如下；发布后二次复审发现的问题与修复见 0.8.2 复审修复。**

- **暂停文件 7 天清理冲突**：`cleanupOldDownloadCache` 跳过暂停快照对应版本的 `.part`/分片，避免暂停超过
  7 天后文件被删而快照仍恢复导致从 0 重下；补回归测试。
- **设置行补全字节/总大小**：暂停态设置行改为 `Download paused · N% · downloaded / total` /
  `下载已暂停 · N% · downloaded / total`，对齐 ROADMAP D3；中英文测试同步。
- **限速确定性测试补齐**：新增虚拟时钟下 1/2/4 分片端到端共享限速测试（测试配置 rate=262,144 B/s，
  即 256 KiB/s；断言合计吞吐受长期平均下界约束且不过度限速），`TokenBucketRateLimiterTest` 保留。
- **名实与坏味道收敛**：0.8.1 移除了 `PausedDownload.pausedAtMillis`（二次复审发现破坏 0.8.0 公开
  兼容，见上节恢复）；`UpdateManager` 抽取 `abortActiveDownload` 与暂停相位归一化 helper；暂停快照
  `UpdateInfo` JSON 编解码收敛到 `UpdateInfoJsonCodec`（上节已扩展到 `cached_*` 字段）。
- **文档/真机口径修正**：`SECURITY.md` 补 `paused_download` 持久化说明；`TESTING.md` 补 R-11/R-12 真机
  验收项；README/ROADMAP 澄清限速为「长期平均不超过上限（允许首秒 1 秒容量突发）」；真机 3s 窗口
  采样 309–315KB/s 不能作为严格上限证明（未精确扣除 adb 开销且含突发），真机仅验证共享限速器工作，
  严格上限由虚拟时钟测试验证。
- 本地完整门禁通过：三模块 369 例（core 210 / Android 64 / Compose 95）、sample Debug、三模块 Release、
  lint Debug+Release、publishToMavenLocal、consumer smoke、4 个 python 校验。

### 0.8.1 检查清单

- [x] 暂停文件 7 天清理冲突修复 + 回归测试
- [x] 暂停态设置行补齐已下载/总大小 + 中英文测试
- [x] 虚拟时钟 1/2/4 分片端到端合计吞吐测试
- [x] `PausedDownload.pausedAtMillis` 移除（二次复审后恢复）、`abortActiveDownload`/相位 helper、`UpdateInfoJsonCodec` 收敛（后续扩展）
- [x] `SECURITY.md`/`TESTING.md` R-11/R-12/README/ROADMAP 文档与限速口径修正
- [x] 版本/CHANGELOG/文档坐标切到 0.8.1
- [x] 完整发布门禁、tag `v0.8.1`、GitHub Release 与制品验证

### 0.8.1 发布记录

- 版本：`0.8.1`（`VERSION_NAME=0.8.1`）；CHANGELOG `[0.8.1] - 2026-12-29`。
- 发布提交：`bed9216 chore(release): 发布 0.8.1`；tag `v0.8.1` → `bed9216`；
  GitHub Release：https://github.com/IAmKings/ReleaseKite/releases/tag/v0.8.1（非 draft、非 prerelease）。
- 本地完整门禁通过：三模块 369 例（core 210 / Android 64 / Compose 95）、sample Debug、三模块 Release、
  lint Debug+Release、publishToMavenLocal、consumer smoke、4 个 python 校验。
- CI `52496470465`、Docs site `52496470630`、Publish GitHub Packages `52496482380` 均 success（attempt 1）。
- GitHub Packages 6 个 0.8.1 制品（releasekite-core pom/jar、releasekite pom/aar、releasekite-compose pom/aar）回读 200。
- JitPack `v0.8.1` 构建状态 `ok`；三模块 pom/module/jar|aar 共 9 个制品回读 200。
- 文档站已显示「当前版本 v0.8.1」。

## 0.8.0 下载控制与限速（已发布）

**状态：0.8.0 已发布（2026-12-29）；D1–D4 / M0–M4 完成，367 例测试、完整发布门禁与真机冒烟通过。**

### 目标

在 0.7.x 的安装可观测性与 PackageInstaller 路径之上，把下载从「可观测、可自适应」升级为「可控」：
用户可以暂停/恢复下载（跨进程保留 `.part` 与分片进度），宿主可以设置全局下载带宽上限（单流与并行
分片共享），并在 Compose 弹窗提供控制入口。默认 `downloadMaxBytesPerSecond=0`（不限速）、
`downloadSegments=1`、默认 `installMode=LEGACY_INTENT` 与既有公开 API 保持源码兼容。

### 范围（Must）

| 编号 | 内容 | 状态 |
|---|---|---|
| D1 | **暂停/恢复状态机与持久化**：`UpdateManager` 新增 `pauseDownload()` / `resumeDownload()`；暂停时及时取消当前 Work 并保留 `.part`/`.segments`，以持久化暂停快照跨进程恢复；继续时重建下载任务并从已下载字节续传。`UpdatePhase.Downloading` 以可选 `paused` 字段表达暂停态（不新增 sealed 子类、不破坏既有构造器/when）；`UpdateStore` 增带默认实现的暂停快照读写，旧自定义 Store 无需改动；并发暂停/恢复/开始新下载/看门狗/迟到 WorkState 必须幂等且不误判为失败。 | [x] |
| D2 | **全局下载限速**：`ReleaseKiteConfig` 末尾新增 `downloadMaxBytesPerSecond: Long = 0L`（0=不限速，负数构造时拒绝）；`DownloadRequest`/Worker input 契约透传 `max_bytes_per_second`（缺省 0）；core 实现单流/分片共享的令牌桶限速器（单调时钟、取消可中断、空闲无额外开销），`HttpUpdateDownloader` 对 APK 响应体按上限读取，多分片长期平均合计吞吐不超过配置上限（桶容量 1 秒配额允许首秒突发）；不限速时走原路径不增加延迟/分配。 | [x] |
| D3 | **Compose 控制入口与文案**：暂停态弹窗/设置行展示「已暂停」与已下载字节/总大小；`ReleaseKiteActions` 末尾新增可选 `onPause`/`onResume`（默认 no-op，保持旧构造调用兼容），`ReleaseKiteHost` 接线 `manager.pauseDownload()/resumeDownload()`；中英文资源与可访问性文案同步；暂停状态不可被误当作错误/可取消关闭。 | [x] |
| D4 | **文档、全门禁、真机验收与发布收尾**：CHANGELOG/API_CONTRACT/ARCHITECTURE/INTEGRATION/TESTING/README/网站/skill 坐标同步；完整门禁与 CI；真机验证暂停/恢复（保留 `.part`/分片进度）与限速行为；tag `v0.8.0`、GitHub Release、GitHub Packages 与 JitPack 制品验证。 | [x] |

### Should（争取，不阻塞）

- **通知栏暂停/恢复动作**：需先解决广播 receiver 在无进程内 Manager 配置时如何安全重建配置/恢复任务；
  设计通过后纳入，否则留在 0.8.x。
- **运行时调整限速/显示当前限速**：评估在不重建 Work 的前提下更新令牌桶速率；未确认前不承诺。
- **结构性坏味道收敛**：0.7.2 复审保留的 `UpdatePhase.Downloading`/`DownloadWorkState` 四元组
  Data Clumps 与 `UpdateManager` Divergent Change；评估在不破坏公开构造器签名前提下的值对象抽取/
  职责拆分，作为独立小步提交，不阻塞 D1–D4。
- **Maven Central**：仍需确认命名空间、GPG 签名密钥与 Secrets；未确认前继续不阻塞发布。

### 明确不做（0.8.0）

- 无发布端 per-chunk 摘要协议时的段级校验（依赖上游协议，继续延后）；
- 跨线路多源分片（单链接方案稳定后再评估）；
- OkHttp/HTTP2 替换、Play Core 依赖、静默安装、默认镜像策略变更、新增语种；
- 不改变默认行为：`downloadSegments=1`、`downloadMaxBytesPerSecond=0`、`installMode=LEGACY_INTENT`。

### 验收标准

1. **基线不回退**：0.7.2 的 342 个测试全部继续通过；默认 `downloadSegments=1`、不限速与既有安装/
   下载/取消/重试语义不变；所有新增公开参数在末尾且有默认值，旧位置构造调用与旧自定义
   `UpdateStore`/`UpdateInstaller` 源码兼容。
2. **暂停/恢复正确性**：暂停后状态为暂停态并尽快停止网络写入，`.part`/分片文件保留；继续时从已下载
   字节续传（单流与分片均覆盖）；暂停状态跨进程重启可恢复；暂停过程中不产生错误弹窗，迟到 WorkState
   不覆盖暂停态；恢复后进度/速度/ETA 继续正常。
3. **限速正确性**：单流与 2/4 分片在配置上限下长期平均合计吞吐不超过上限（容量 1 秒配额允许首秒突发；模拟时钟可确定性测试）；0 或负数
   边界符合契约（0=不限速，负数构造拒绝）；取消/超时及时中断限速等待；无有效速度样本/流结束不显示
   错误进度。
4. **UI/事件与 API 兼容**：暂停态中英文文案、按钮回调、不可误关闭规则与可访问性断言通过；旧
   `ReleaseKiteActions` 位置调用可编译；`UpdateManager.events` 不新增破坏穷举 `when` 的 sealed 子类
   （暂停态通过 `state` 观测，或仅在确认兼容后扩展）。
5. **门禁与发布**：三模块单测、sample Debug、三模块 Release、lint Debug+Release、`publishToMavenLocal`、
   consumer smoke、4 个 Python 校验全绿；CI、Docs site、GitHub Packages、JitPack 制品验证通过；真机
   完成暂停→杀进程→恢复与限速冒烟记录。
6. **文档与进度**：CHANGELOG/API_CONTRACT/ARCHITECTURE/INTEGRATION/TESTING/README/文档站/skill 与
   本页范围 checkbox、里程碑、进度记录同步。

### 里程碑

- [x] **M0 基线固化与设计评审**：确认 0.7.2 发布状态与干净工作树；记录 342 例基线（core 192 / Android 62 /
  Compose 88）；完整本地门禁通过；在 `ARCHITECTURE.md` §14 记录暂停/恢复状态机、暂停快照持久化、
  WorkManager 取消/重建时序、令牌桶限速与 API 兼容边界。
- [x] **M1 Core 暂停/恢复状态机与持久化**：D1 模型、Manager 动作、暂停快照存储、续传/并发回归测试。
- [x] **M2 全局限速与 Worker/契约**：D2 限速器、单流/分片接入、Config/Request/Worker 契约与确定性测试。
- [x] **M3 Compose 控制入口与文案**：D3 暂停态 UI、Actions/Host 接线、中英文与交互回归测试。
- [x] **M4 文档、全门禁、真机验收与发布收尾**：D4 文档同步、完整门禁、真机冒烟、tag `v0.8.0` 与发布验证。

### 0.8.0 进度记录

- **2026-12-29**：建立 0.8.0「下载控制与限速」规划与 M0–M4 任务树；确定 D1 暂停/恢复、D2 全局限速、
  D3 Compose 控制入口、D4 文档/门禁/真机验收/发布；明确默认不限速与源码兼容边界，per-chunk 摘要与
  多源分片继续延后。下一步从 M0 基线固化与设计评审开始。
- **2026-12-29（M0 完成）**：确认 0.7.2 发布状态与干净工作树（规划 commit `3982324`）；基线完整本地
  门禁通过：三模块 342 例（core 192 / Android 62 / Compose 88）、sample Debug、三模块 Release、
  lint Debug+Release、publishToMavenLocal、consumer smoke、4 个 python 校验。完成设计评审并写入
  `docs/ARCHITECTURE.md` §14：`Downloading.paused` 无新 sealed 子类；暂停快照持久化契约与跨进程恢复；
  代际隔离迟到 Work/不自动恢复；单次 `download()` 共享令牌桶限速、0 值快速路径与可注入时钟；旧 API
  源码兼容边界。M1 待开始。
- **2026-12-29（M1 完成）**：实现 D1 暂停/恢复核心：
  `UpdatePhase.Downloading.paused`（默认 false）、`PausedDownload` 与 `UpdateStore.pausedDownload()`/
  `savePausedDownload()`（InMemory + SharedPrefs 持久化，旧 Store 默认实现兼容）；
  `UpdateManager.pauseDownload()` 取消当前 Work/清理看门狗/递增代际/保留快照，`resumeDownload()` 按当前
  配置重新入队并续传；`Init` 从快照恢复暂停态且不自动续传；`dismiss`/切通道/新检查/失败清理快照；
  `claimWorkEvent` 暂停态隔离迟到 Work；Worker 取消路径清理进度通知。新增 9 例测试：
  `AppUpdateManagerTest` 8 例（暂停保进度与迟到 Work、恢复入队/快照清理、重复暂停与 dismiss、
  冷启动恢复不自动续传、已安装丢弃快照、暂停拦截未绑定入队、旧 Store 进程内暂停恢复、setChannel
  清理快照）+ `SharedPrefsUpdateStoreTest` 暂停快照跨实例往返/清理；单流 `.part` 与分片保留由既有
  取消/续传测试覆盖。三模块测试 351 例（core 200 / Android 63 / Compose 88）；本地完整门禁通过
  （三模块 351 例、sample Debug、三模块 Release、lint Debug+Release、publishToMavenLocal、consumer smoke、
  4 个 python 校验）。M2 待开始。
- **2026-12-29（M2 完成）**：实现 D2 全局限速：`ReleaseKiteConfig.downloadMaxBytesPerSecond`（默认 0，
  负数构造拒绝）、`DownloadRequest.maxBytesPerSecond`、Worker input `max_bytes_per_second`（缺省/负值
  安全回退 0）与 Worker 重建配置透传；core `TokenBucketRateLimiter` / `TransferThrottle`（容量 1 秒
  突发、单调时钟、可取消 delay 等待、大请求切片、时钟/等待可注入）；`HttpUpdateDownloader` 在单次
  `download()` 内为单流、线路重试与全部并发分片共享同一限速器，仅 APK 响应体计费，0 值不创建限速器。
  新增 9 例测试：`TokenBucketRateLimiterTest` 4 例（突发/稳态、大请求切片、并发共享桶、取消等待）、
  `UpdateApiAndDownloaderTest` 2 例（1/2/4 分片共享限速器与合计字节、0 值不创建）、配置负值拒绝 1、
  契约 `max_bytes_per_second` 往返/缺省/负值回退 1、Manager `DownloadRequest` 透传 1；三模块测试 360 例
  （core 208 / Android 64 / Compose 88）；本地完整门禁通过（360 例、sample Debug、三模块 Release、lint
  Debug+Release、publishToMavenLocal、consumer smoke、4 个 python 校验）。M3 待开始。
- **2026-12-29（M3 完成）**：实现 D3 Compose 控制入口：`ReleaseKiteActions` 末尾新增可选
  `onPause`/`onResume`（默认 no-op），`ReleaseKiteHost` 自动接线 `manager.pauseDownload()`/
  `resumeDownload()`；下载弹窗新增非暂停态「暂停」按钮（`releasekite_update_pause` testTag）、暂停态
  「Download paused / 下载已暂停」标题、暂停提示、进度与「继续下载」按钮（`releasekite_update_resume`）；
  暂停态保持不可取消（返回键/点外部无效）；设置行暂停态显示 `Download paused · N% / 下载已暂停 · N%`；
  中英文资源同步。新增 7 例测试：弹窗暂停/继续回调 2、取消保护 2、设置行 1、中文弹窗/行 2；三模块测试
  367 例（core 208 / Android 64 / Compose 95）。本地完整门禁通过（367 例、sample Debug、三模块 Release、
  lint Debug+Release、publishToMavenLocal、consumer smoke、4 个 python 校验）。M4 待开始。
- **2026-12-29（M4 真机冒烟）**：设备 23078PND5G（Android 14 / API 34，简体中文）；`sample` 临时配置
  `downloadSegments=4`、`downloadMaxBytesPerSecond=300_000`，下载公开 ZhiBox v0.1.17 APK（70,445,669B）。
  - 暂停：下载到分片合计 4,050,374B（UI 5% · 3.6 MB / 67.2 MB）点击「暂停」后，2s 采样分片字节保持
    4,050,374 不变；UI 显示「下载已暂停 / 下载已暂停，继续后将从中断处恢复。 / 继续下载」；`paused_download`
    快照落库（downloadedBytes=3,772,262）。
  - 跨进程恢复：强杀 `io.github.releasekite.sample` 后重新打开，仍显示「下载已暂停」与 5% · 3.6 MB /
    67.2 MB /「继续下载」，4 个分片文件合计 4,050,374B 保留。
  - 恢复续传：点击「继续下载」后进入「正在下载更新」，暂停快照清除；分片从 4,050,374B 增长到 9,755,910B
    （4 个分片均有增长）并继续到 23MB+，确认从既有分片续传而不是从 0 重下。
  - 限速冒烟（非严格上限证明）：4 分片共享 300,000B/s 令牌桶；3s 固定 sleep 窗口采样分片合计字节为
    309,589 / 315,392 B/s（计算分母仅用 3s，未扣除 adb shell 命令耗时，真实墙钟略大于 3s；且令牌桶允许
    1 秒容量突发，该采样值略高于 300,000B/s，不能据此断言「未突破上限」）。本轮真机仅验证 4 分片共享
    限速器工作、下载持续进行且吞吐在约 300KB/s 量级；严格上限由虚拟时钟确定性测试（令牌桶 +
    1/2/4 分片端到端）覆盖。
  - 验证后已恢复普通 sample 配置并重装 sample debug（versionCode 1 / versionName 0.0.1），临时配置未保留。
  - 版本与文档已切 0.8.0；完整本地发布门禁通过：三模块 367 例（core 208 / Android 64 / Compose 95）、
    sample Debug、三模块 Release、lint Debug+Release、publishToMavenLocal、consumer smoke、4 个 python 校验。
  - 随后完成 tag `v0.8.0`、GitHub Release 与制品验证（见下条 0.8.0 发布记录）。
- **2026-12-29（0.8.0 发布）**：`VERSION_NAME=0.8.0`、CHANGELOG `[0.8.0] - 2026-12-29`；README/文档站/
  INTEGRATION/TESTING/skill 坐标切到 0.8.0 / v0.8.0；提交 `3e79e70` `chore(release): 发布 0.8.0`；
  tag `v0.8.0` → `3e79e70`；GitHub Release
  https://github.com/IAmKings/ReleaseKite/releases/tag/v0.8.0 （Latest，非 draft/prerelease）。
  CI `52482015547`、Docs site `52482015503`、Publish GitHub Packages `52482022387` 均 attempt 1 success；
  GitHub Packages 6 个 0.8.0 制品回读 200；JitPack 构建 `ok` 且三模块 9 个制品回读 200；文档站显示 v0.8.0。

## 0.7.2 复审修复（已发布）

**状态：0.7.2 已发布（2026-12-29）；Standards/Spec 复审发现修复完成，342 例测试与完整发布门禁通过。**

### 已修复

- **事件发射顺序**：`DownloadCompleted` 改为经 `Event.EmitUpdateEvent` + `Effects` 发送，事件与状态迁移
  都在 `dispatch`/`eventLock` 顺序内。
- **接收器主线程 IO 与崩溃风险**：`InstallResultReceiver`/`PackageReplacedReceiver` 用 `goAsync()` 把
  store 读取/落盘与通知清理切到后台线程，并捕获异常记录日志，不再在主线程同步 `commit()`、不因持久化
  失败崩溃。
- **接收器误报**：`PackageReplacedReceiver` 仅在存在 ReleaseKite `installerLaunchedVersion` 或
  `downloadedVersion` 标记时记录 `SUCCESS`；Play 商店等外部自更新被忽略。
- **同步安装失败事件**：`InstallResult.Failed` 路径补发 `InstallFinished(FAILED)`（含 failure 文本）；
  `dismiss()` 清理 `InstallNotCompleted` 时同步清理待安装记录，文档与实现一致。
- **新增回归测试**：facade 自定义 `UpdateInstaller` 注入与版本名传递、默认 `installMode` 装配、
  PackageInstaller 会话提交、接收器后台落盘与外部更新忽略、同步安装失败事件；共 342 例
  （core 192 / Android 62 / Compose 88）。
- **坏味道收敛**：ETA 格式化抽到 core `UpdateFormat.formatEta` 供 Android/Compose 共用；Compose 安装
  原因文案映射收敛到 `installReasonCopy` 单一映射。
- **保留的架构性坏味道**：`UpdatePhase.Downloading`/`DownloadWorkState` 的四元组 Data Clumps 与
  `UpdateManager` 的 Divergent Change 属于跨公开模型/状态机的结构性重构，本补丁未改变公开构造器签名，
  留待后续版本评估。
- **门禁**：完整本地发布门禁通过（三模块 342 例、sample Debug、三模块 Release、lint Debug+Release、
  publishToMavenLocal、consumer smoke、4 个 python 校验）。
- **2026-12-29（0.7.2 发布）**：`VERSION_NAME=0.7.2`、CHANGELOG `[0.7.2] - 2026-12-29`；README/文档站/
  INTEGRATION/TESTING/skill 坐标切到 0.7.2 / v0.7.2。提交 `8ca59f8` `chore(release): 发布 0.7.2`；
  tag `v0.7.2` → `8ca59f8`；GitHub Release
  https://github.com/IAmKings/ReleaseKite/releases/tag/v0.7.2 （Latest，非 draft/prerelease）。
  CI `52453814618`、Docs site `52453814659`、Publish GitHub Packages `52453821941` 均 attempt 1 success；
  GitHub Packages 6 个 0.7.2 制品回读 200；JitPack `ok` 且三模块 9 个制品回读 200；文档站显示 v0.7.2。

## 0.7.1 安装结果回调修复（已发布）

**状态：0.7.1 已发布（2026-12-29）；真机验证发现已修复，337 例测试与完整发布门禁通过。**

### 问题与修复

- 自定义 `PACKAGE_INSTALLER` 真机验证发现：冷启动时 `onAppEntered` 与 `onAppResumed` 先后消费同一保留的
  非成功安装结果，会重复发出 `InstallFinished`；且 `InstallNotCompleted` 状态下 `onAppResumed` 不再尝试
  消费，早期 `UNKNOWN` 无法被随后到达的取消/拦截/失败原因覆盖。
- 修复：`consumeInstallOutcome` 在已展示同一 `version/reason/detail` 时幂等返回 true 不再发事件；
  `reduceResolveInstallerOutcome` 对已展示同一 `UNKNOWN` 同样幂等；`reduceAppResumed` 将
  `InstallNotCompleted` 纳入重新消费范围。新增 `consumeInstallOutcomeIsIdempotentAcrossEnteredAndResumed`。

### 真机端到端验证记录（2026-12-29）

设备：23078PND5G，Android 14（API 34），简体中文；测试包 `io.github.releasekite.sample` 临时调试构建
（v1 versionCode 1001 / v2 1002，同一 debug 签名，且配置 `installMode=PACKAGE_INSTALLER`）。

- **真实 PackageInstaller 成功路径**：临时 v1 通过 `PackageInstaller` 会话发起 v2 更新，拉起系统
  MIUI 安装确认页并选择继续更新；系统返回 `INSTALL_SUCCEEDED: Session installed`，安装后版本为
  versionCode 1002 / versionName `0.7.0-e2e-v2`；`SharedPrefsUpdateStore` 记录 `SUCCESS`，新进程
  Manager 消费后只发出一次 `InstallFinished(SUCCESS)`，待安装结果与安装器标记清空、`last_success_at`
  更新，页面显示 0.7.0-e2e-v2。
- **真实 PackageInstaller 取消路径**：在系统安装确认页点取消更新，`InstallResultReceiver` 收到
  `INSTALL_FAILED_ABORTED: User rejected permissions` 并持久化 `CANCELLED`，应用仍为 1001；回到主界面
  后 Manager 消费并只发出一次 `InstallFinished(CANCELLED)`，Compose 显示「安装未完成 / 已取消安装，
  更新未完成。准备好后可重新更新。」。
- **拦截/失败状态注入（非真实 Play Protect 拦截）**：向 `InstallResultReceiver` 注入
  `STATUS_FAILURE_BLOCKED` / `STATUS_FAILURE_INVALID`，验证 `BLOCKED` / `FAILED` 持久化、Manager 只发
  一次对应 `InstallFinished`、Compose 显示对应中文原因与系统 detail；点击「知道了」后结果清空。
- 真实系统 Play Protect 拦截未在本次真机演练中触发；其状态码映射由单元测试与上述状态注入覆盖。
- 临时调试入口与 sample 变更已在验证后移除，未纳入发布代码；设备已恢复为普通 sample debug 构建
  （versionCode 1 / versionName 0.0.1）。
- 修复回归测试 337 例完整门禁通过（三模块单测、sample Debug、三模块 Release、lint Debug+Release、
  publishToMavenLocal、consumer smoke、4 个 python 校验）。
- **2026-12-29（0.7.1 发布）**：提交 `4c23863` `fix(core): 修复安装结果重复消费并补真机验证记录`；
  tag `v0.7.1` → `4c23863`；GitHub Release
  https://github.com/IAmKings/ReleaseKite/releases/tag/v0.7.1 （Latest，非 draft/prerelease）。
  CI `52443553343`、Docs site `52443553440`、Publish GitHub Packages `52443559902` 均 attempt 1 success；
  GitHub Packages 6 个 0.7.1 制品回读 200；JitPack `ok` 且三模块 9 个制品回读 200；文档站显示 v0.7.1。

## 0.7.0 安装与生态（已发布）

**状态：0.7.0 已发布（2026-12-29）；M1–M4 完成，336 例测试与完整发布门禁通过。**

### 目标

在 0.6.x 下载体验之上，把安装结果可观测性、平台安装路径与宿主集成能力补齐；
默认 `installMode=LEGACY_INTENT`、默认 `downloadSegments=1` 与既有公开 API 源码兼容。

### 范围（Must）

| 编号 | 内容 | 状态 |
|---|---|---|
| M1 | **安装结果细分与事件流**：新增 `InstallOutcomeKind`（SUCCESS/CANCELLED/BLOCKED/FAILED/UNKNOWN）与 `InstallOutcome`；`UpdatePhase.InstallNotCompleted` 追加 `reason`/`detail`（默认 UNKNOWN，旧构造兼容），Compose 按原因展示中英文文案与行文案；`UpdateManager.events: SharedFlow<UpdateEvent>`（CheckCompleted/DownloadStarted/DownloadCompleted/DownloadFailed/InstallStarted/InstallFinished，best-effort）；`UpdateStore.pendingInstallOutcome()/savePendingInstallOutcome()` 默认实现兼容旧自定义 Store；Manager 在冷启动/回前台消费结果；`UpdateInstaller.install(apk, versionName)` 可选重载。 | [x] |
| M2 | **平台安装路径**：`UpdateInstallMode.PACKAGE_INSTALLER`（默认 LEGACY_INTENT）通过 `PackageInstaller` 会话写入并提交；`InstallResultReceiver` 映射成功/用户取消/Play Protect 拦截/失败，`STATUS_PENDING_USER_ACTION` 拉起系统确认；`PackageReplacedReceiver` 监听 `MY_PACKAGE_REPLACED` 记录成功；结果持久化并跨进程消费；库清单声明两个 receiver（`exported=false`）。 | [x] |
| M3 | **宿主生态**：`ReleaseKite.initialize(..., installer = ...)` 支持注入自定义 `UpdateInstaller`（Play In-App Updates/企业分发适配，可配合移除 `REQUEST_INSTALL_PACKAGES` 权限变体）；INTEGRATION 增加安装结果细分、PackageInstaller 路径、事件订阅示例与 Play In-App Updates/无权限变体指南；API_CONTRACT/ARCHITECTURE/README/文档站同步。 | [x] |
| M4 | **文档、全门禁与发布收尾**：CHANGELOG/TESTING/ARCHITECTURE/API_CONTRACT/README/网站/skill 坐标同步；完整门禁（单测、Debug/Release、lint、publishToMavenLocal、consumer smoke、Python 校验）；tag `v0.7.0`、GitHub Release、GitHub Packages 与 JitPack 制品验证。 | [x] |

### 条件项 / 明确不进 0.7.0

- **Maven Central**：需要命名空间、GPG 签名密钥与 Secrets 确认；当前未提供凭据，不阻塞 0.7.0，
  检查清单保留在 `skills/releasekite/references/maintainer.md`。
- 0.6.0 未做 Should（暂停/恢复、限速、per-chunk 摘要、多源分片）继续延后到后续版本评估；
- 不引入 Play Core 依赖、不改默认 `LEGACY_INTENT` 行为、不实现静默安装、不做多语言新增语种。

### 验收标准

1. 默认 `installMode=LEGACY_INTENT` 与既有公开 API（含位置参数构造）源码兼容；旧测试全部通过。
2. PackageInstaller 状态映射正确区分取消/拦截/失败/成功；`PENDING_USER_ACTION` 不落终态；
   `MY_PACKAGE_REPLACED` 记录成功；结果跨 `SharedPrefs` 实例持久化，Manager 冷启动/回前台消费，
   `dismiss()` 清理结果与标记；旧路径 versionCode 未变落 `UNKNOWN`。
3. 宿主可收集 `manager.events`；可注入自定义 `UpdateInstaller`；事件为 best-effort 不阻塞状态机。
4. 文档同步、全门禁通过、CI/Docs/Release 成功，GitHub Packages 6 制品与 JitPack 三模块 9 制品回读 200。

### 里程碑

- [x] **M0 基线固化**：0.6.1 发布状态与 322 例基线。
- [x] **M1 安装结果细分与事件流**。
- [x] **M2 PackageInstaller / MY_PACKAGE_REPLACED 路径**。
- [x] **M3 宿主事件与生态文档**。
- [x] **M4 文档、全门禁与发布收尾**。

### 0.7.0 进度记录

- **2026-12-29**：完成 M1–M3 实现与单测：新增 `InstallOutcomeKind/InstallOutcome`、`UpdateEvent`、
  `UpdateStore.pendingInstallOutcome/savePendingInstallOutcome`、`UpdateInstaller.install(apk, versionName)`
  与 `ReleaseKiteConfig.installMode`；Manager 消费安装结果并广播事件；Android 接入 PackageInstaller
  会话、`InstallResultReceiver`、`PackageReplacedReceiver`；Compose 按取消/拦截/失败/未知展示中英文文案；
  测试 336 例（core 190 / Android 58 / Compose 88）。
- **2026-12-29（0.7.0 发布）**：完整发布门禁通过（三模块 336 例、sample Debug、三模块 Release、lint
  Debug+Release、publishToMavenLocal、consumer smoke、4 个 python 校验）。`VERSION_NAME=0.7.0`、
  CHANGELOG `[0.7.0] - 2026-12-29`，README/文档站/INTEGRATION/TESTING 与 skill 坐标切到 0.7.0 / v0.7.0；
  提交 `f61ce73` `chore(release): 发布 0.7.0`；tag `v0.7.0` → `f61ce73`；GitHub Release
  https://github.com/IAmKings/ReleaseKite/releases/tag/v0.7.0 （Latest，非 draft/prerelease）。
  CI `52438533990`、Docs site `52438533946`、Publish GitHub Packages `52438545862` 均 attempt 1 success；
  GitHub Packages 6 个 0.7.0 制品回读 200；JitPack 构建 `ok`，三模块 POM/module/jar/aar 共 9 个制品回读 200；
  文档站显示「当前版本 v0.7.0」。Maven Central 仍因未提供签名密钥/Secrets 保持条件项。

## 0.6.1 通知栏与文案补丁（已发布）

**状态：0.6.1 已发布（2026-12-29）；P1–P4 完成，322 例测试与完整发布门禁通过。**

### 范围

| 编号 | 内容 | 状态 |
|---|---|---|
| P1 | **通知栏速度/ETA**：`AndroidUpdateNotifier.progressNotification()/notifyProgress()` 追加可选 `bytesPerSecond`/`etaSeconds`；Worker 透传采样结果；未知 ETA 只显示速度，无样本保持版本+百分比；中英文资源同步。 | [x] |
| P2 | **Compose 设置行速度/ETA**：下载态展示速度与 ETA（无 ETA 只显示速度，无速度保持百分比）。 | [x] |
| P3 | **Compose 更多文案**：弹窗下载态无速度样本显示「正在准备下载…」；校验态新增完整性与签名说明；中英文同步。 | [x] |
| P4 | **测试、文档与发布收尾**：Android 通知/格式化测试、Compose 中英文 UI 测试；CHANGELOG/TESTING/ARCHITECTURE/API_CONTRACT/README/网站坐标同步；门禁、tag、Release 与制品验证。 | [x] |

### 明确不进 0.6.1

- 暂停/恢复、限速、per-chunk 摘要、多源分片（继续作为 0.6.0 未做 Should，在后续版本评估）；
- 0.7.0「安装与生态」功能（另立章节与里程碑）。

### 0.6.1 进度记录

- **2026-12-29**：实现通知栏速度/ETA 与 Compose 速度/格式化文案；新增 `AndroidUpdateNotifierTest` 4 例、
  `DownloadMetricsTest` 格式化 1 例、`ReleaseKiteUpdateRowTest` 2 例、`ReleaseKiteUpdateDialogZhTest` 1 例；
  三模块测试 322 例（core 185 / Android 53 / Compose 84）。
- **2026-12-29（0.6.1 发布）**：完整发布门禁通过（三模块 322 例、sample Debug、三模块 Release、lint
  Debug+Release、publishToMavenLocal、consumer smoke、4 个 python 校验）。提交 `d0c5aa6`
  `chore(release): 发布 0.6.1`；tag `v0.6.1` → `d0c5aa6`；GitHub Release
  https://github.com/IAmKings/ReleaseKite/releases/tag/v0.6.1 （Latest，非 draft/prerelease）。
  CI `52435197896`、Docs site `52435197901`、Publish GitHub Packages `52435204960` 均 attempt 1 success；
  GitHub Packages 6 个 0.6.1 制品回读 200；JitPack `ok` 且三模块 9 个制品回读 200；文档站显示
  「当前版本 v0.6.1」。

## 0.6.0 下载体验（已发布）

**状态：0.6.0 已发布（2026-12-29）；M1–M3 与复审修复全部完成，314 例测试与完整发布门禁通过。**

### 目标

在 0.5.x 架构收敛与状态机交付守卫之上，把下载从「只有进度百分比」升级为可观测、可自适应、
网络友好的下载体验；保持 `downloadSegments=1` 默认行为与公开 API 向后兼容。

### 范围（Must）

| 编号 | 内容 | 状态 |
|---|---|---|
| D1 | **下载速度/ETA 观测与展示**：`UpdatePhase.Downloading` 与 `DownloadWorkState` 新增 `bytesPerSecond`/`etaSeconds`（默认 0/-1，兼容旧构造）；Worker 用单调时钟按 1s 采样并写入 WorkManager progress（`bytes_per_second`/`eta_seconds`）；Manager 透传；Compose 弹窗显示速度与剩余时间（未知 ETA 只显示速度）。 | [x] |
| D2 | **自适应分片数与网络策略**：`downloadSegments=0` 自适应（1=关闭、2..16=固定优先）；按非计量网络、文件大小（1MiB 起 2..8 片）与下行带宽估计（慢网收缩 2/4 片）决定；`adaptiveSegmentsUnmeteredOnly` 默认仅 Wi‑Fi/非计量网络启用，计量网络回退单流；Worker 以任务开始快照传网络/带宽提示与开关，补策略与集成测试。 | [x] |
| D3 | **单段重试/线路熔断复核**：验证自适应分片下每段 2 次有限重试（每片最多 3 次请求）与重试耗尽后线路失败计数/冷却协作，补回归与文档。 | [x] |
| D4 | **文档、全门禁与发布收尾**：CHANGELOG/TESTING/ARCHITECTURE/API_CONTRACT/README/网站同步，完整门禁与 CI。 | [x] |

### Should（争取，不阻塞）

- 暂停/恢复（复用 `.part`/分片续传 + 调度器取消/重建）与限速设计评估；
- 有发布端 per-chunk 摘要时的段级校验；
- 跨线路全覆盖的多源分片评估（单链接方案稳定后再做）；
- 下载速度/ETA 的通知栏展示与更多 Compose 文案。

### 明确不做（0.6.0）

- OkHttp/HTTP2 替换、Play In-App Updates、Maven Central、默认镜像策略变更。

### 验收标准

1. 现有 295+ 例测试保持通过，新增 D1/D2 回归；默认 `downloadSegments=1` 行为不变。
2. 增量字段/配置均有默认值，旧调用源码兼容；Worker input keys 与 `DownloadWorkState` 映射同步。
3. 进度/速度/ETA 在模拟时钟下确定性测试，未知总大小/回退字节/非正时间差安全返回未知。
4. 完整门禁（三模块单测、Debug/Release、lint、publishToMavenLocal、consumer smoke、Python 校验）通过；CI/Docs 成功。

### 里程碑

- [x] **M0 基线固化**：0.5.2 发布状态；基线门禁与测试计数（295 例：core 177 / Android 41 / Compose 77）。
- [x] **M1 下载速度/ETA 观测与展示**：D1 实现、Worker 采样、Compose 展示与测试。
- [x] **M2 自适应分片与网络策略**：D2 + D3。
- [x] **M3 文档/门禁/发布**：D4 完成；版本号/CHANGELOG/文档坐标、完整门禁、tag `v0.6.0`、GitHub Release 与制品验证全部完成。

### 0.6.0 进度记录

- **2026-12-29**：建立 0.6.0「下载体验」计划。M1 完成：`UpdatePhase.Downloading` 与
  `DownloadWorkState` 新增速度/ETA 字段（默认值兼容）；Worker 单调时钟采样并写入
  `bytes_per_second`/`eta_seconds`；Manager 透传；Compose 弹窗显示速度/剩余时间；
  `estimateTransferMetrics` 纯函数、scheduler 映射、core 状态透传与格式化测试补齐。M1 本地完整门禁通过
  （三模块 301 例 = core 178 / Android 45 / Compose 78、sample Debug、三模块 Release、lint Debug+Release、
  publishToMavenLocal、consumer smoke、4 个 python 校验）；0.6.0 正式版本与发布尚未开始。
- **2026-12-29（M2）**：实现 `downloadSegments=0` 自适应分片：`AdaptiveSegmentPolicy` 按非计量网络、
  文件大小（1MiB 起 2..8 片）与下行带宽估计（慢网收缩 2/4 片）选片；`adaptiveSegmentsUnmeteredOnly`
  默认仅 Wi‑Fi/非计量网络启用（计量网络回退单流）；`1` 关闭、`2..16` 固定显式优先。Worker 传入
  网络非计量标志与 `linkDownstreamBandwidthKbps` 估计；`DownloadRequest`/Worker input `segments` 允许 0。
  新增 `AdaptiveSegmentPolicyTest` 3 例、下载器自适应 3 例与 Contract 1 例，测试 308 例
  （core 184 / Android 46 / Compose 78）；D2/D3 完成。M2 本地完整门禁通过（三模块 308 例、sample Debug、
  三模块 Release、lint Debug+Release、publishToMavenLocal、consumer smoke、4 个 python 校验）；M3 文档/
  发布待收尾。提交 `225ac73` 已推送 main；CI `52366912726`（首次 attempt 因 Robolectric 依赖下载
  `IOException` 失败，重跑 attempt 2 success）与 Docs site `52366912717` success。
- **2026-12-29（0.6.0 M1/M2 复审修复）**：修复 `adaptiveSegmentsUnmeteredOnly` 未透传到
  `DownloadRequest`/Worker input 导致 Android 路径恒为 true；开关经 `adaptive_segments_unmetered_only`
  默认 true 透传并补契约往返测试；`adaptiveSegmentsUnmeteredOnly` 与 `DownloadWorkState` 速度/ETA
  字段移到构造器末尾保持位置参数兼容；Worker 合并为任务开始时一次网络快照（互联网/非计量/下行带宽
  估计一致，下载中切换网络仅下次任务生效）；契约负值段数安全回退 1（不误开自适应），补 0 自适应与
  越界回退测试；`formatSpeed`/`formatEta` 用于弹窗展示并补中英文 UI 断言；D3 补自适应分片每段重试
  上限 2 与重试耗尽后线路失败计数/6h 冷却断言；Worker 用 `TransferSampler` 以首个进度为采样基线，
  避免续传旧字节虚增首秒速度并补纯 JVM 测试；同步 API_CONTRACT/INTEGRATION/ARCHITECTURE/api-usage
  文档。测试 314 例（core 185 / Android 48 / Compose 81）。D3 回归按分片 Range 端点分组断言
  「每片 ≤3 请求且至少一片耗尽 2 次重试」，避免并发取消导致总请求数抖动。本地完整门禁通过（三模块
  314 例、sample Debug、三模块 Release、lint Debug+Release、publishToMavenLocal、consumer smoke、
  4 个 python 校验）。提交 `e3bda46`（审查修复）与 `ec6b96c`（稳定 D3 并发断言）已推送 main；
  CI `52424569104` 与 Docs site `52424569099` 均 attempt 1 success。0.6.0 版本号/tag/Release 尚未执行。
- **2026-12-29（0.6.0 发布准备）**：`VERSION_NAME=0.6.0`；CHANGELOG 切 `[0.6.0] - 2026-12-29`；
  README、文档站首页、INTEGRATION、TESTING 与 skill 坐标切到 0.6.0 / v0.6.0，并补充 0.6.0 更新亮点；
  完整发布门禁通过（三模块 314 例、sample Debug、三模块 Release、lint Debug+Release、
  publishToMavenLocal、consumer smoke、4 个 python 校验）。提交 `3fb60e7` `chore(release): 发布 0.6.0`；
  tag `v0.6.0` → `3fb60e7`；GitHub Release
  https://github.com/IAmKings/ReleaseKite/releases/tag/v0.6.0 （Latest，非 draft/prerelease）。
  CI `52427076575`、Docs site `52427076597`、Publish GitHub Packages `52427110061` 均 attempt 1 success；
  GitHub Packages 6 个 0.6.0 制品（core pom/jar、releasekite pom/aar、compose pom/aar）回读 200；
  JitPack 构建状态 `ok`，三模块 POM/module/jar/aar 共 9 个制品回读 200；文档站已显示「当前版本 v0.6.0」。

## 0.5.2 交付守卫补全（已发布）

**状态：0.5.2 已发布（2026-12-29）；复审修复全部完成，295 例测试与完整发布门禁通过。**

### 范围与验收

- **G1 待安装恢复纳入交付守卫**：`PrepareInstallPending` 签发强类型 `DeliveryToken`；
  `PendingVerificationFailed`/`PendingNeedsInstallPermission`/安装器终态全部校验 token。
- **G2 安装器挂起窗口保护**：`launchInstaller` 启动前与返回后复验 token；旧交付不写
  `markInstallerLaunched`、不派发旧 `InstallerLaunched`/`InstallerFailed`。
- **G3 单入口 reducer**：删除直锁的 `persistValidatedDownload`；`markDelivered` 经
  `dispatch(ClaimDownloadDelivery)`，`isDeliveryCurrent` 经 `dispatch(IsDeliveryCurrent)`。
- **G4 类型与文档**：`DeliveryToken` 值类替换裸 `Long`/可空 token；ARCHITECTURE 文件职责表补充
  `UpdateDeliveryGuard.kt`；待安装恢复与安装器挂起三例回归，测试总数 295。
- **里程碑**：M1 复审修复 [x]；M2 回归测试与文档 [x]；M3 本地完整门禁 [x]；M4 0.5.2 版本/tag/Release/
  Packages/JitPack [x]。
- **进度**：提交 `8aa1c89` 完成复审修复；提交 `25284c6` `chore(release): 发布 0.5.2`，tag `v0.5.2` →
  `25284c6`；GitHub Release https://github.com/IAmKings/ReleaseKite/releases/tag/v0.5.2 （Latest，非 draft/
  prerelease）；CI `52356066103`、Docs site `52356066289`、Publish GitHub Packages `52356073834` success；
  GitHub Packages 6 个 0.5.2 制品回读 200；JitPack 构建 `ok`、三模块与制品清单生成（CDN 边缘偶发 404）；
  线上文档站显示「当前版本 v0.5.2」。

## 0.5.1 状态机交付守卫（已发布）

**状态：0.5.1 已发布（2026-12-29）；G1–G4、M1–M4、292 例测试与完整发布门禁全部完成。**

### 参考 Sonlet 状态机的评估

参考仓库：https://github.com/IAmKings/Sonlet （本地 `Sonlet` main@`c41b0d3`）。其状态机可借鉴点：

- **命令串行 + 独立 Job 槽位**：`DictationController` 所有命令经 Channel 单循环串行处理，
  `modelPrepareJob`/`sessionJob`/`cleanupJob` 分持，避免清理任务互相覆盖；
- **`SessionGenerationGuard` 两阶段交付**：`beginSession` 开窗、`finishSession` 保留待消费窗口、
  `confirmDelivered` 确认关窗、`revoke/invalidateAll` 无条件撤销；迟到/重复结果用 sessionId 与
  resultId 双重校验；
- **清理归属校验**：旧 session 的异步清理/迟到回调不得改写新 session 状态；
- **故障注入测试**：延迟消费、取消/切后台后旧结果、旧 session 迟到回调、重复回调均有回归。

ReleaseKite 已有单入口 `dispatch(Event)` reducer + `StoreSnapshot` + `Effects`，不照搬 Channel actor
（保留 `onRequestId` 同步绑定契约与无新增线程/无界队列约束）；本轮只引入其守卫思想。

### 范围（Must）

- **G1 交付守卫**：新增 `UpdateDeliveryGuard`（退休 workId 有界集合 + delivery token 窗口 +
  `markDelivered`/`confirmDelivery`/`revokeDelivery`）。
- **G2 迟到结果隔离**：失败/取消/被替换 `workId` 的 `SUCCEEDED/RUNNING` 被忽略；校验在途时切通道、
  新下载或失败会撤销 token，迟到校验/落库/安装结果不得覆盖新状态；保留进程重启历史 SUCCEEDED
  的 `consumedWorkId` 去重语义。
- **G3 回归测试**：`UpdateDeliveryGuardTest`（4 例）+ Manager 迟到成功、校验中切通道（2 例）。
- **G4 文档与门禁**：CHANGELOG/ARCHITECTURE/TESTING/ROADMAP 同步，完整门禁与 CI 通过。

### 里程碑

- [x] **0.5.1-M1**：Sonlet 状态机调研与方案评估（本页）
- [x] **0.5.1-M2**：UpdateDeliveryGuard + UpdateManager 集成 + 回归测试
- [x] **0.5.1-M3（当前发布门禁）**：文档同步、完整本地门禁、CI/Docs 完成（README/网站版本坐标在正式发布时更新）
- [x] **0.5.1-M4**：版本号/CHANGELOG `[0.5.1]`/tag `v0.5.1`/GitHub Release/GitHub Packages/JitPack 完成

### 0.5.1 进度记录

- **2026-12-29**：完成 Sonlet `DictationController`/`SessionGenerationGuard`/状态机测试与文档调研；
  落地 `UpdateDeliveryGuard` 并接入 `UpdateManager` 成功校验/落库/安装/切通道/失败路径；新增
  `UpdateDeliveryGuardTest` 4 例、Manager 迟到成功和校验中切通道回归 2 例。
- **2026-12-29**：提交 `54f7b7e` 推送 main；本地完整门禁通过（三模块 292 例 = core 174 / Android 41 /
  Compose 77、sample Debug、三模块 Release、lint Debug+Release、publishToMavenLocal、consumer smoke、
  4 个 python 校验）；CI run `52341041761`、Docs site run `52341041614` 均 success。**0.5.1 版本号/
  CHANGELOG [0.5.1]/tag v0.5.1/GitHub Release/制品验证尚未执行**，待确认后按 maintainer 流程发布。
- **2026-12-29（0.5.1 发布）**：完成 0.5.1 发版：`VERSION_NAME=0.5.1`、CHANGELOG `[0.5.1] - 2026-12-29`；
  README、文档站首页/文档、INTEGRATION、TESTING 与 skill 坐标切到 0.5.1，README/文档站新增 0.5.1
  状态机交付守卫亮点。发布前完整门禁通过（三模块 292 例、sample Debug、三模块 Release、lint Debug+Release、
  publishToMavenLocal、consumer smoke、4 个 python 校验）。提交 `18180af` `chore(release): 发布 0.5.1`；
  tag `v0.5.1` → `18180af`；GitHub Release
  https://github.com/IAmKings/ReleaseKite/releases/tag/v0.5.1 （Latest，非 draft/prerelease）。
  CI `52343980126`、Docs site `52343980258`、Publish GitHub Packages `52343997445` 均 success；
  GitHub Packages 6 个 0.5.1 制品（releasekite-core pom/jar、releasekite pom/aar、releasekite-compose
  pom/aar）回读 200；JitPack 构建状态 `ok`、三个模块与制品清单生成（CDN 边缘刚构建后仍偶发 404，
  属外部缓存抖动）；线上文档站显示「当前版本 v0.5.1」。
- **2026-12-29（0.5.1 发布后复审修复，已纳入 0.5.2）**：修复复审发现的交付守卫缺口：`DeliveryToken`
  强类型化；待安装恢复流程签发并校验 token；`markDelivered` 经 `dispatch(ClaimDownloadDelivery)`
  单入口；安装器启动前/返回后复验 token，旧交付不写 `markInstallerLaunched`/不派发旧安装器结果；
  补待安装恢复、安装器挂起 Launched/Failed 三例回归。测试 295 例（core 177 / Android 41 / Compose 77）。

## 0.5.0 架构收敛（已发布）

**状态：0.5.0 已发布（2026-12-29）；R1–R5、三轮复审修复、286 例测试与完整发布门禁全部完成。**

### 目标

在 0.4.0 功能与可靠性收口的基础上，把下载器与状态机从「大文件 + 零散同步」重构为可独立测试的
组件，同时补齐 0.4.0 明确延后的取消/测试项，并开放更新源扩展点。**不引入用户可见的新下载功能**；
默认行为、公开 API 与 `downloadSegments=1` 语义保持兼容。

### 范围（Must，阻塞 0.5.0）

| 编号 | 内容 | 状态 |
|---|---|---|
| R1 | [x] **安全 HTTP 抽取**：新增 `SafeHttpClient`，统一手动重定向（≤5 跳）、逐跳 HTTPS + host 白名单、Range 头注入与镜像前缀校验；`HttpUpdateDownloader` 与 `GitHubUpdateSource`（API/元数据）复用同一实现，删除重复的 `openFollowingRedirects` 逻辑。 | [x] |
| R2 | [x] **下载器拆分**：抽出 `SegmentStore`（`.segments` 目录/plan/分片进度/清理/组装准备）、`PartVerifier`（大小 + SHA-256 + 原子改名）与 `SegmentDownloader`/`RouteAttempt`；`HttpUpdateDownloader` 公开构造器与 `UpdateDownloader` 接口不变，既有行为与错误分类不变。 | [x] |
| R3 | [x] **承接 0.4.0 延后项**：S1 取消/超时时主动 `disconnect` 在途连接（单流 + 分段）；S2 `MockHttpsServer` 支持多连接并发并补真正并行的分片测试；S3 补 416、缺失/非法 `Content-Range`、分片截断/损坏清理、取消后状态等边界测试并修复暴露的问题。 | [x] |
| R4 | [x] **UpdateManager 状态机串行化**：所有状态迁移经单一串行事件入口（事件队列 + 单线程消费或等价 reducer），替代散落的 `@Synchronized` 最小锁；保持公开 API/状态语义，并发回归测试覆盖 `startDownload`/`onWorkState`/`onAppResumed`/看门狗/检查结果交错。 | [x] |
| R5 | [x] **UpdateSource 可注入与 ETag**：`ReleaseKite.initialize` 支持宿主提供自定义 `UpdateSource`（或 API base 配置），默认仍为匿名 `api.github.com`；`GitHubUpdateSource` 支持 `If-None-Match`/304 并使用缓存信息，补单测；文档说明私有仓库/企业内网/自建更新源接入方式。 | [x] |

### Should（争取本版完成，不阻塞）

- [x] 0.5.0 的 **UpdateStore 接口拆分评估**：把检查状态、安装状态等按职责读写接口分离，给出兼容迁移方案（不在本版强制破坏实现方）。评估结论记录在 `docs/ARCHITECTURE.md` §13：本版不破坏性拆分，新增 ETag 能力采用带默认实现的接口方法。
- [x] **OkHttp/HTTP2 迁移评估**：只做连接复用、取消中断与依赖成本的 POC 结论文档，本版不切换依赖。结论见 `docs/ARCHITECTURE.md` §13：`SafeHttpClient` + 主动断连已覆盖当前需求，暂不引入依赖。
- [x] 状态机 reducer 的文档化：`docs/ARCHITECTURE.md` 增加事件/状态迁移图与不变量清单；`docs/API_CONTRACT.md` 同步签名字段与错误分类。

### 明确不放进 0.5.0（继续延后）

- 自适应分片数、仅 Wi‑Fi 自动开启、限速/速度/ETA 展示；
- per-chunk 摘要校验、跨线路同时分片的多源下载；
- Play In-App Updates、`ACTION_MY_PACKAGE_REPLACED` 细分安装结果；
- 多语言扩展、Maven Central 发布、默认镜像策略变更；
- 依赖切换（OkHttp 等）、Android API/Compose 大版本升级。

### 验收标准（0.5.0 发布门禁）

1. **基线不回退**：`v0.4.0` 的 254 个测试用例全部继续通过；`downloadSegments=1`、镜像回退、断点续传、
   错误分类、强制/灰度/安装/取消语义与 0.4.0 完全一致。
2. **新增测试**：R1 安全 HTTP 重定向/白名单/Range/镜像前缀用例；R2 分段拆分后既有分段用例通过；
   R3 S1/S2/S3 用例；R4 并发状态迁移用例；R5 自定义 UpdateSource 与 ETag/304 用例。
3. **兼容性**：`UpdateDownloader`、`UpdateManager`、`UpdatePhase`、`UpdateStore`、`ReleaseKite.initialize`
   既有调用保持源码兼容；新增能力均为可选参数/默认实现，不改变默认行为；`UpdateStore` 不新增必填成员。
4. **构建与门禁**：三模块单测、sample Debug、三模块 Release、lint Debug+Release、`publishToMavenLocal`、
   consumer smoke、4 个 python 校验全部通过；CI、Docs site、GitHub Packages、JitPack 按 0.4.0 发布流程验证。
5. **文档与进度**：CHANGELOG `[0.5.0]`、API_CONTRACT、ARCHITECTURE、INTEGRATION、TESTING、SECURITY、
   README、skill 与 `docs/ROADMAP.md` 同步；本页范围 checkbox、里程碑和进度记录在发布前更新完成。
6. **性能/资源**：无新增默认网络请求（ETag 仍为一次条件请求）；取消/超时能及时关闭在途连接；不新增线程池
   或无界队列；分段并发上限仍为配置值（1..16）。

### 里程碑

- [x] **M0 基线固化**：确认 `v0.4.0` 发布状态与干净工作树；跑一遍三模块单测 + full gate 作为基线；
  记录基线 commit/测试数到本页；不改生产代码。
- [x] **M1 下载层拆分**：R1 SafeHttpClient + R2 SegmentStore/PartVerifier/SegmentDownloader；保持
  `HttpUpdateDownloader` 公开 API 与所有既有下载测试通过。
- [x] **M2 取消与测试基础设施**：R3 S1（主动断连）、S2（并发 Mock 服务端）、S3（416/非法 Range/损坏分片等）。
- [x] **M3 状态机串行化**：R4 事件队列/reducer 替换 `@Synchronized` 最小锁，补并发交错测试。
- [x] **M4 更新源扩展**：R5 自定义 UpdateSource/API base + ETag/304；补单测与接入文档。
- [x] **M5 文档/门禁/发布**：文档同步、本地完整门禁与 CI/Docs site 完成；`VERSION_NAME=0.5.0`、CHANGELOG `[0.5.0]`、README/文档站/skill 坐标同步；tag `v0.5.0`、GitHub Release、GitHub Packages 6 制品 200、JitPack 构建 `ok`（CDN 边缘偶发 404 抖动）。

### 0.5.0 进度记录

- **2026-12-28**：0.4.0 已发布（`v0.4.0` → `19c60ce`；随后文档进度提交 `0b7dda5`）；建立 0.5.0 范围、
  验收标准与 M0–M5 里程碑；M0 基线固化开始。
- **2026-12-28**：M0 完成：基线（commit `0b7dda5`）完整门禁通过（254 例：core 139 / Android 38 / Compose 77）。
  M1 完成：新增 `SafeHttpClient` 统一重定向/逐跳 HTTPS+host 白名单/Range/镜像校验，`HttpUpdateDownloader`
  与 `GitHubUpdateSource`（API/元数据）均改用它；拆出 `SegmentStore`、`PartVerifier`、`SegmentDownloader`、
  `RouteAttempt`，`HttpUpdateDownloader` 公开 API 与 companion 测试入口保持兼容；新增 `SafeHttpClientTest`
  6 例（重定向、白名单、Range、镜像 host、最多 5 跳）。core 145 例全绿；M2 开始。
- **2026-12-28**：M2 完成：新增取消/超时主动断连（`withDisconnectOnCancel`，单流/分片/`.sha256`），
  `MockHttpsServer` 改为每连接独立线程并支持慢速分块响应；新增真正并行分片、416/缺失/非法
  `Content-Range` 回退单流、损坏分片重下、SHA 失败清理分段、慢速单流/分片取消等 8 例。
  core 153 / Android 38 / Compose 77 = 268 全绿；M3 开始。
- **2026-12-28**：M3 完成：`UpdateManager` 引入单一 `dispatch(Event)` + `reduce` 事件 reducer，
  状态/代际/看门狗/入队/成功去重/安装迁移全部经该入口，删除散落 `@Synchronized`；网络、校验、
  安装等挂起副作用放锁外；新增强制校验/下载交错、校验中并发 `onAppResumed` 不重复安装等并发回归。
- **2026-12-28**：M4 完成：`ReleaseKite.initialize` 新增 `updateSource` / `releasesApiBase` 可选参数，
  默认共享 `SharedPrefsUpdateStore`；`GitHubUpdateSource` 支持 `If-None-Match`/304 复用缓存，
  `UpdateStore` 新增带默认实现的 ETag 方法并在 SharedPrefs/InMemory 实现（按通道隔离、清缓存一并清）；
  `SafeHttpClient` 区分重定向码与 304；新增 ETag/304、无缓存 304、facade 注入/API base 测试。
  M5 开始：文档同步、全门禁与发布收尾。
- **2026-12-28**：M5 文档与本地门禁完成：同步 CHANGELOG、API_CONTRACT、ARCHITECTURE（状态机 reducer、
  Should 评估结论 §13）、INTEGRATION（自定义更新源/API base）、SECURITY、TESTING（277 例矩阵）、
  skill 参考与 ROADMAP；本地完整门禁通过（三模块单测 277 例、sample Debug、三模块 Release、
  lint Debug+Release、publishToMavenLocal、consumer smoke、4 个 python 校验）。提交 `a4128cf` 已推送
  main，CI run `52306626139` 与 Docs site run `52306625988` 均 success。**0.5.0 版本号/tag/
  GitHub Release 尚未执行**，待确认后按 `skills/releasekite/references/maintainer.md` 发布。
- **2026-12-28（复审修复）**：修复复审的两个硬性违规并补 304 语义：① `SafeHttpClient.openFollowingRedirects`
  改为 suspend，逐跳 `responseCode` 经 `responseCodeCancellable()` 监听取消，取消/超时覆盖建连、
  重定向与等响应头阶段；新增重定向响应头/分片响应头取消测试。② `UpdateManager` 的 store 写、
  notifier、scheduler.cancel、日志、文件删除/清理全部改为 reducer 收集的 `Effects`，在释放
  `transitionLock` 后按事件顺序执行；文件存在性检查移到 reducer 外。③ `GitHubUpdateSource` 收到 304
  后仍重新拉取 `-update.json`，避免灰度/强制独立调整不生效；文档明确 `updateSource`/`releasesApiBase`
  只改变版本发现、非 GitHub/私有资产需自定义调度器与 Worker/下载器。测试 280 例
  （core 162 / Android 41 / Compose 77）。
- **2026-12-28（复审第二轮修复）**：① API/元数据响应体读取纳入取消监听并逐块 `ensureActive()`，
  source catch 先还原取消；② ETag `If-None-Match` 改为仅首跳发送，不随重定向外泄；③ store 读取
  统一移到 `dispatch` 内的 `StoreSnapshot`（`transitionLock` 外），reducer 只使用快照并收集
  `Effects`，`routeHealth` 解析改为副作用事件；④ 文档补充 GitHub Enterprise 资产仍需镜像/高级装配。
  新增源响应体取消、初始头仅首跳等测试。测试 283 例（core 165 / Android 41 / Compose 77）。
- **2026-12-28（复审第三轮修复）**：① 304 重拉 `-update.json` 前重置 rollout/minSupported，元数据失败
  回退默认 100%/非强制；② ETag 改为待 Manager 接受对应缓存后才提升（pending ETag），避免新 ETag
  配旧缓存；③ `startCheckInternal`/`verifyCachedForcedInternal` 使用事件快照的持久化通道，修复冷启动
  `Init` 尚未同步时立即检查误用 STABLE 的窗口；补对应 3 例回归。测试 286 例
  （core 168 / Android 41 / Compose 77）。
- **2026-12-28（最终复审）**：Standards 与 Spec 两轴终审确认达到发布质量、无剩余硬性代码问题；修复
  `API_CONTRACT.md` 的 ETag 持久化时序描述（提交 `590fc1a`）。最终完整门禁通过（三模块 286 例、
  sample Debug、三模块 Release、lint Debug+Release、publishToMavenLocal、consumer smoke、4 个 python
  校验）；CI `52329675131`、Docs site `52329675269` success（`d5e7057` CI `52327801294` 亦 success）。
  **0.5.0 版本号/tag/GitHub Release 尚未执行**，待确认后按 `skills/releasekite/references/maintainer.md` 发布。
- **2026-12-29（0.5.0 发布）**：完成 0.5.0 发版：`VERSION_NAME=0.5.0`、CHANGELOG `[0.5.0] - 2026-12-29`；
  README、文档站首页/文档、INTEGRATION、TESTING 与 skill 坐标切到 0.5.0；新增 0.5.0 更新亮点与
  Release notes。发布前完整门禁通过（三模块 286 例、sample Debug、三模块 Release、lint Debug+Release、
  publishToMavenLocal、consumer smoke、4 个 python 校验）。提交 `e881fff` `chore(release): 发布 0.5.0`；
  tag `v0.5.0` → `e881fff`；GitHub Release
  https://github.com/IAmKings/ReleaseKite/releases/tag/v0.5.0 （Latest，非 draft/prerelease）。
  CI `52334218280`、Docs site `52334218279`、Publish GitHub Packages `52334275431` 均 success；
  GitHub Packages 6 个 0.5.0 制品（releasekite-core pom/jar、releasekite pom/aar、releasekite-compose
  pom/aar）回读 200；JitPack 构建状态 `ok`、三个模块与制品清单生成（CDN 边缘刚构建后仍偶发 404，
  属外部缓存抖动）；线上文档站显示「当前版本 v0.5.0」。

## 0.4.0 定位

**主题：把多分片下载做成可靠能力，并清掉审查发现的正确性问题。**

`main` 上已有未发布的 `downloadSegments` 单链接多分片下载（Range 并发 + `.part.segments`
断点续传）。0.4.0 不引入新的大型产品功能，目标是把已合入的分片能力与下载/安装/状态机链路
的可靠性问题一起收口，使 `downloadSegments` 可以放心开启。

## 0.4.0 实施范围

### 必须项（阻塞发布）

| 编号 | 问题 | 处理方案 | 状态 |
|---|---|---|---|
| A1 | `UpdateSource` / `UpdateManager` / `Installer` 的泛 `catch (Exception)` 吞掉 `CancellationException` | 先 `catch (CancellationException) { throw e }`，再做业务异常分类；补取消语义测试 | [x] |
| A2 | WorkManager `observe()` 取 `infos.firstOrNull()` 可能拿到被 `REPLACE` 的旧 WorkInfo | 按当前绑定的 `workId` 选择 WorkInfo；旧任务状态不得污染当前下载状态；补替换场景测试 | [x] |
| A3 | `setBackoffCriteria` 已配置但 Worker 从不返回 `Result.retry()`，配置无效 | 0.4.0 移除无效 backoff 配置；自动重试策略留待后续版本单独评估 | [x] |
| B1 | 分段下载回退单流时进度倒退 | 下载器进度回调单调化 + Worker 侧 `downloadedBytes` 只增不减；补回退进度测试 | [x] |
| B2 | `.segments/plan` 只记录「总长:分片数」，资产内容变化可能复用旧分片 | plan 绑定资产身份（URL / 版本 / SHA-256 / tag），不匹配即清空重下；补失效测试 | [x] |
| B3 | 分段路径磁盘/文件异常落到 `Network`，且峰值磁盘/错误分类不准确 | 修正空间预检；分片写入、组装、plan 写入的 `IOException` 分类为 `InsufficientSpace`/`FileUnavailable`；补测试 | [x] |
| B4 | 关闭分段或单流模式下当前版本 `.segments` 目录长期残留 | 单流路径启动时清理当前版本分段目录；成功/失败/切换配置统一清理 | [x] |
| B5 | 单个分片瞬时失败一次就整条线路失败 | 每段对 `Network`/`Timeout` 做有限重试（2 次），仍失败才交给线路回退；补重试测试 | [x] |
| C1 | `startDownload` 只清 `installerLaunchedVersion` 未清 `installerLaunchedVersionCode` | 两个安装器标记成对清理 | [x] |
| C2 | 关键安装/下载标记使用 `SharedPreferences.apply()`，进程被杀时可能未落盘 | `installerLaunchedVersion*`、`downloadedVersion/Path` 改用 `commit()` 同步落盘 | [x] |
| C3 | `UpdateManager` 跨字段状态迁移存在并发窗口 | 最小版：关键状态迁移统一加锁（不加公开 API、不跨挂起点持锁）；完整 reducer/串行事件队列重构留 0.5.0 | [x] |
| D1 | `downloadMirrors` 只校验前后缀，畸形 URL 运行期被静默忽略 | 构造期校验 `URL(prefix).host` 非空；补非法 URL 测试 | [x] |
| D2 | 默认第三方镜像的信任链与隐私取舍未文档化 | 在 `SECURITY.md` 写明 `.sha256` 也走镜像时的信任边界（最终兜底是 APK 签名）；`INTEGRATION.md` 写默认镜像的隐私/可用性说明与关闭方式 | [x] |

### 不阻塞发布、争取本版完成（Should）

| 编号 | 内容 | 状态 |
|---|---|---|
| S1 | 取消/超时时主动断开在途连接，缩短阻塞读等待（分段路径至少覆盖）——延后到 0.5.0 | [ ] |
| S2 | 分段测试服务端支持并发连接，验证多分片真正并行与失败取消——延后到 0.5.0 | [ ] |
| S3 | 补 416、缺失/非法 `Content-Range`、分片截断/损坏后清理、WorkManager 状态替换回放等边界测试——部分完成（WorkManager 替换、空间预检已补），其余延后 | [ ] |
| S4 | 文档测试计数与测试矩阵同步；评估去掉手工计数漂移 | [x] |

## 验收标准（0.4.0 发布门禁）

1. **功能行为**：`downloadSegments=1`（默认）行为与 0.3.0 完全一致；开启分片后 4 段并发、
   断点续传、不支持 Range 自动回退单流均通过回归。
2. **修复覆盖**：A1–A3、B1–B5、C1–C3、D1–D2 均有对应实现与测试（文档项以评审为准）。
3. **测试**：三模块单测全绿（现有 243 例 + 本版新增），`python3 scripts/test-*.py` 全绿，
   `scripts/consumer-smoke.sh` 通过。
4. **构建/门禁**：`sample:assembleDebug`、三模块 `assembleRelease`、`lintDebug` + `lintRelease`
   全部 `BUILD SUCCESSFUL`；无 secrets/keystore 变更。
5. **兼容性**：不破坏现有公开 API；不新增 `UpdateStore` 字段（`installerLaunchedVersionCode`
   已在 0.3.0 引入）；`UpdatePhase` 不新增子类。
6. **发布材料**：CHANGELOG `[0.4.0]` 汇总本版内容；README / docs / skill 的当前版本坐标同步；
   tag `v0.4.0` 对应版本提交；GitHub Release 非 draft/prerelease。
7. **CI/制品**：CI 与 Docs site 在本版提交上 success；GitHub Packages 与 JitPack `v0.4.0`
   制品可下载（按发布流程验证）。
8. **进度归档**：本文件的范围 checkbox、里程碑状态与进度记录在发布前更新完毕。

## 里程碑

### M1 正确性修复（A1–A3、C1、D1）

- [x] A1 取消语义修复与测试
- [x] A2 WorkManager 当前任务状态选取与测试
- [x] A3 移除无效 backoff 配置
- [x] C1 安装器标记成对清理与测试
- [x] D1 镜像 URL 构造期校验与测试
- 里程碑门禁：核心/Android 单测全绿；`./gradlew :releasekite-core:test :releasekite:testDebugUnitTest`

### M2 分段下载收口（B1–B5）

- [x] B1 进度单调
- [x] B2 plan 绑定资产身份
- [x] B3 磁盘与 IO 错误分类
- [x] B4 废弃 `.segments` 目录清理
- [x] B5 分片级有限重试
- 里程碑门禁：分段下载回归用例全绿（含新增失效/重试/回退/错误分类用例）

### M3 状态机与持久化（C2、C3）

- [x] C2 关键标记 `commit()`
- [x] C3 最小版状态迁移加锁
- 里程碑门禁：core/Android 单测全绿；并发相关新增用例通过

### M4 文档与发布（D2、S1–S4）

- [x] D2 安全/接入文档补齐镜像信任与隐私说明
- [x] S4 文档计数同步；S1–S3 延后到 0.5.0（见进度记录）
- [x] CHANGELOG / API_CONTRACT / TESTING / ARCHITECTURE / README / skill 同步
- [x] 全门禁 + CI + 发布制品验证（按 `skills/releasekite/references/maintainer.md`；JitPack 构建 ok，CDN 边缘偶发 404）
- 里程碑门禁：验收标准 1–8 全部勾选

## 明确不放进 0.4.0（延后）

- `UpdateManager` 拆成纯 reducer + 协调器（完整重构）
- `HttpUpdateDownloader` 拆分、三套 HTTP/重定向白名单逻辑合并
- OkHttp/HTTP2 替换、连接池、协程级取消
- 自适应分片数、仅 Wi‑Fi 自动开启、限速/速度/ETA 展示
- per-chunk 摘要校验（当前仍以整文件 SHA-256 + 安装前签名为准）
- `UpdateSource` 可注入/自定义 API 源、ETag 条件请求、Gitee/企业内网源
- Play In-App Updates、`ACTION_MY_PACKAGE_REPLACED` 等安装结果细分
- 多语言扩展、Maven Central 发布、默认镜像策略变更（仅补文档，不改默认值）

## 后续方向（0.4.0 之后，按版本迭代）

### 0.5.0：架构收敛

- `UpdateManager` 状态机拆成纯 reducer + 副作用协调器，统一串行事件队列；
- `UpdateDownloader` 拆分（`SafeRedirectClient` / `SegmentStore` / `PartVerifier` / `RouteAttempt`），
  统一 `GitHubUpdateSource`、元数据抓取与下载器的重定向/白名单逻辑；
- `UpdateSource` 开放注入与 API base 配置（自建更新源、企业内网、Gitee 等），支持 ETag/If-None-Match；
- 评估 OkHttp/HTTP2 迁移。

### 0.6.0：下载体验

计划与里程碑已移至页面上方「0.6.0 当前迭代：下载体验」；本轮 M1 已落地速度/ETA，D2 自适应分片与
Should 项（暂停/恢复、限速、段级摘要、多源分片）在该节跟踪。

### 0.7+：安装与生态

- 安装结果细分（用户取消 / Play Protect 拦截 / 安装失败），
  `ACTION_MY_PACKAGE_REPLACED` / `PackageInstaller` 路径；
- Play In-App Updates 指南、可移除 `REQUEST_INSTALL_PACKAGES` 的变体；
- Maven Central 发布、多语言、宿主可观测事件回调、示例与文档站完善。

### 0.8.0：下载控制与限速

计划与里程碑见页面上方「0.8.0 当前迭代：下载控制与限速」；聚焦暂停/恢复（跨进程保留 `.part`/分片
进度）、单流/分片共享的全局限速、Compose 控制入口及文档/门禁/真机验收/发布。per-chunk 摘要与多源
分片继续延后，Maven Central 仍为凭据条件项。

## 进度记录

- **2026-12-28**：完成 0.4.0 范围与验收标准评审，本文件建立；开始 M1 实施。
- **2026-12-28**：M1–M3 完成并落地：取消语义、WorkManager 状态归属、移除无效 backoff、
  分片进度单调/plan 资产身份/IO 错误分类/残留清理/分片重试、安装标记成对清理与 commit、
  UpdateManager 最小串行化、镜像 URL 校验、D2 文档均完成。测试：core 139 / Android 38 /
  Compose 77 = 254 全部通过（新增 8 例，含取消语义、调度替换、分段失效/重试/清理/空间/进度、
  标记清理、镜像校验、磁盘预检）。S1（取消主动断连）与 S2（并发测试服务端）延后到 0.5.0，
  S3 部分完成。
- **2026-12-28**：本地完整门禁通过：4 个 python 校验、三模块单测（core 139 / Android 38 / Compose 77 =
  254）、sample assembleDebug、三模块 assembleRelease、lint Debug+Release、publishToMavenLocal、
  consumer smoke。代码已提交 `0f32e72` 并推送 main，CI（`52277655032`）与 Docs site（`52277655181`）
  均 success；**0.4.0 版本号/tag/GitHub Release 尚未执行**，待确认后按 `skills/releasekite/references/maintainer.md` 发布。
- **2026-12-28（0.4.0 发布）**：完成 0.4.0 发版：`VERSION_NAME` 0.4.0、CHANGELOG `[0.4.0] - 2026-12-28`、
  README/docs/index/INTEGRATION/skill 当前版本坐标同步；提交 `19c60ce` `chore(release): 发布 0.4.0`；
  tag `v0.4.0` → `19c60ce`；GitHub Release https://github.com/IAmKings/ReleaseKite/releases/tag/v0.4.0
  （Latest、非 draft/prerelease）；CI `52289854706` success、Docs site `52289854693` success
  （线上显示「当前版本 v0.4.0」）、Publish GitHub Packages `52289882865` success（6 制品 200）；
  JitPack 构建状态 `ok`、目录清单完整（CDN 边缘本次偶发 404，与 0.3.0 发布时相同的缓存抖动）。
- **2026-12-28（代码审查修复）**：修复审查发现的 4 类问题：
  1) 关键标记 `commit()` 不再在 UI 线程/持锁执行（null 清理改 `apply()`，非空标记在锁外 commit；
     `markInstallerLaunched` 合并两枚标记为一次 commit），并处理 commit 失败（抛错/记录日志，不静默）；
  2) 锁范围扩展到 `onWorkState`、`handleDownloadSucceeded`、`installPendingIfAnyLocked`（磁盘/校验在锁外），
     新增并发 `startDownload` 回归测试；
  3) 分段文件 `close()` 失败归类为 `FileUnavailable`，新增只读目录分类测试；
  4) 补齐 C2 持久化测试与文档/API 契约同步。测试：core 139 / Android 38 / Compose 77 = 254 全绿。
  修复提交 `ae2118c` 已推送，CI（`52282415190`）与 Docs site（`52282415060`）均 success；
  全门禁（三模块单测、sample Debug、三模块 Release、lint、publishToMavenLocal、consumer smoke）通过。
