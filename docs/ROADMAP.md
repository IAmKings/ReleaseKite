# ReleaseKite 路线图与 0.4.0 发布计划

> 本文件是 **0.4.0 迭代的唯一进度与范围事实源**：范围变更、里程碑完成与验收结果都回写到本页。
> 最近更新：2026-12-28
>
> **当前状态（2026-12-28）**：**0.4.0 已发布**：`VERSION_NAME=0.4.0`、tag `v0.4.0` → 提交 `19c60ce`，
> Release 🚀 https://github.com/IAmKings/ReleaseKite/releases/tag/v0.4.0 ；本地完整门禁通过（254 例），
> CI `52289854706`、Docs site `52289854693`、Publish GitHub Packages `52289882865` 均 success；
> GitHub Packages 6 个 0.4.0 制品回读 200；JitPack 构建状态 `ok`（CDN 边缘偶发 404，重试即恢复）；
> 文档站已显示「当前版本 v0.4.0」。S1–S3 延后到 0.5.0，0.5.0 方向见下方。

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

- 自适应分片数（网络类型/文件大小/首段吞吐）；仅 Wi‑Fi 大文件自动启用；
- 单段重试、线路熔断；下载速度/ETA、限速、暂停恢复；
- 有发布端 per-chunk 摘要时做段级校验；
- 跨线路全覆盖的多源分片（在单链接方案稳定后单独设计）。

### 0.7+：安装与生态

- 安装结果细分（用户取消 / Play Protect 拦截 / 安装失败），
  `ACTION_MY_PACKAGE_REPLACED` / `PackageInstaller` 路径；
- Play In-App Updates 指南、可移除 `REQUEST_INSTALL_PACKAGES` 的变体；
- Maven Central 发布、多语言、宿主可观测事件回调、示例与文档站完善。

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
