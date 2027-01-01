# 安全模型

> ReleaseKite 的威胁模型假设「工作目录、网络中间人、镜像服务、GitHub 仓库凭据、自定义源/鉴权凭据」
> 都可能出问题，唯一可信的锚点是**已安装应用自己的签名证书**。任何修改 APK 的尝试都会在安装前
> 被系统签名校验与 `ApkValidator` 拒绝。

## 1. 安全链（按执行顺序）

```text
① 版本发现    默认：HTTPS api.github.com（仓库 public、匿名 API）；0.9.0 自定义源：宿主 UpdateSource 负责
② 资产选择    默认：browser_download_url 必须 https://github.com/；自定义源：apkUrl 必须为 downloadHostAllowlist 内 HTTPS host
③ 校验值      SHA-256 来自 API digest（优先）或同前缀 .sha256 资产（自定义源由 UpdateInfo/manifest 提供）；requireChecksum 默认 true
④ 传输        手动跟随重定向 ≤5 跳；每一跳 HTTPS + host 白名单；GitHub 模式镜像仅可作前缀回退；自定义源模式不使用内置镜像
⑤ 落盘        流式 SHA-256 与期望值逐字节比对；不一致删除 .part 并报 ChecksumMismatch
⑥ 安装前校验  ApkValidator：包名 == 当前应用 && versionCode > 当前 && 签名证书集合一致
⑦ 交付安装    FileProvider 只暴露 cacheDir/releasekite/updates；系统安装器；无静默安装
```

### 1.1 传输层

- **只允许 HTTPS**：API、APK、`.sha256`、`-update.json` 及自定义源资产全部不允许明文；
- **逐跳 host 白名单**：默认 GitHub 模式允许 `github.com`、`objects.githubusercontent.com`、
  `release-assets.githubusercontent.com`（GitHub 资产 302 链）；0.9.0 自定义源模式下仅允许
  `ReleaseKiteConfig.downloadHostAllowlist` 显式列出的 host（初始与重定向目标均必须命中同一白名单）。
  两种模式都不使用 `HttpURLConnection` 自动跳转，避免被重定向到未校验 host；
- **重定向上限 5 跳**：超过即失败，防止重定向环/放大；
- **自定义源鉴权（0.9.0）**：
  - 公共/预签名资产：`downloadHostAllowlist` 非空即进入自定义源下载模式，路径不再限定 GitHub release
    布局；默认 `requireChecksum=true`，仍需 SHA-256/`.sha256` 并通过安装前 `ApkValidator`；
  - 私有/鉴权资产：通过 `ReleaseKite.initialize(..., downloadScheduler = ...)` 注入自定义调度器，并用
    `HttpUpdateDownloader(allowedDownloadHosts = ..., requestHeadersProvider = ...)` 下载；
    `requestHeadersProvider` 返回的请求头**仅每次尝试首跳发送**，重定向（含同 host）一律剥离；
  - token/凭据由宿主在工作线程内存或安全存储中读取，**不得**写入 `DownloadRequest`、WorkManager
    InputData、`ReleaseKiteConfig`、SharedPreferences 或日志；库不会记录或上传鉴权头；
  - 默认 GitHub 模式仍不注入任何 token、不带鉴权头；自定义 `UpdateSource` 的信任根、鉴权与隐私由
    宿主自行负责（本库仍执行 SHA-256、APK 包名/versionCode/签名校验）；
  - 0.10.0 可选模块 `releasekite-source-gitea` 的 `GiteaUpdateSource` 使用 `Authorization: token <token>` 访问
    Gitea API 与受信 metadata host，token 同样仅首跳发送、重定向剥离、不落盘/日志；资产下载仍按
    `downloadHostAllowlist` 或自定义 `downloadScheduler` 执行；
  - 0.12.0 可选模块 `releasekite-source-gitee` 的 `GiteeUpdateSource`：公开仓库 API/附件匿名可访问（实测限流约
    60 次/小时）；私有仓库可选 `tokenProvider` 以 query `access_token=<urlencoded>` 发送到 API 与同 host metadata，
    重定向不保留、不落盘/不日志/不写入 UpdateInfo；私有资产下载仍由宿主 `downloadScheduler` 负责；Gitee 附件 CDN
    跳转到官方 `foruda.gitee.com` 签名地址，内置下载需显式将 `gitee.com`/`foruda.gitee.com` 加入
    `downloadHostAllowlist`，CDN 不保证 Range；
- **镜像威胁模型（默认 GitHub 模式）**：镜像前缀（如 `https://ghproxy.net/`）由宿主配置，镜像 host
  从前缀解析并校验；镜像只处理公开 Release 资产（URL 必须包含本仓库资产路径），镜像不能用于私有仓库；
  镜像被投毒时：API 提供 digest 的资产会被整文件 SHA-256 拒绝；若 Release 只有 `.sha256` 资产且
  直连失败，该 `.sha256` 也可能由镜像提供（镜像可同时伪造 APK 与校验值），此时**最终防线是安装前
  `ApkValidator` 的包名、versionCode 与签名证书比对**，不要单独的 SHA 当作独立信任根；
- **默认镜像与隐私（默认 GitHub 模式）**：`downloadMirrors` 默认内置公共代理，只在直连资产下载失败时按顺序回退；
  代理方可观察到来源 IP、请求时间以及目标仓库/资产路径（不发送 API 检查内容、安装 ID 或凭据）。
  不需要回退时传 `emptyList()` 完全关闭镜像，或覆盖为自己的镜像前缀；0.9.0 自定义源下载模式不自动
  使用内置镜像；
- **元数据同样受约束（默认 GitHub 模式）**：`-update.json` 逐跳校验 + 支持镜像回退，坏 JSON/不可达时回退默认
  值（100%/非强制），不会阻断正常更新，也不会因元数据缺失误强制。自定义源不经过 GitHub 元数据拉取：
  `rolloutPercent`/`minSupportedVersion` 由 `UpdateSource` 返回的 `UpdateInfo`（如 manifest）提供，或由
  宿主 `UpdateSource` 自行获取并合并；`metaUrl` 在自定义源中不会被库自动拉取；
- **自定义 API base / 更新源（0.5.0/0.9.0）**：`releasesApiBase` 必须是 `https://`；配置后其 host 加入
  `SafeHttpClient` 的 API 白名单（仍可重定向到 GitHub 域），沿用同一逐跳校验与 ≤5 跳限制。
  `releasesApiBase` 只改变版本检查 API 端点，不自动放宽下载 host 白名单；自定义资产通过
  `downloadHostAllowlist` 或自定义 `downloadScheduler` 接入。ETag 仅本地持久化并只发送给配置的
  API 端点，用于条件请求（304 复用本地缓存，不新增网络请求，也不会把 ETag 发送给下载镜像或
  自定义鉴权下载）。

### 1.2 完整性

- **SHA-256**：优先使用 GitHub API release asset 的 `digest` 字段；缺失时回退同前缀
  `.sha256` 资产。`requireChecksum = true`（默认）时两者都没有 → `NoChecksum` 拒绝下载；
- 下载完成后**整文件流式校验**，再原子 `rename`，失败删除 `.part`；`.part` 续传只接受
  `206 + Content-Range` 起点一致，否则丢弃半包重下；
- 已知大小用于磁盘预检（单流 `apkSize + 50MB` 留量，分段 `apkSize * 2 + 50MB`）与 UI 展示，
  不作为唯一完整性依据；多分片下载的每片独立落盘，集齐后重组整包再接受整文件校验。

### 1.3 安装前校验（最后防线）

`ApkValidator` 在发起系统安装器**之前**校验：

| 检查 | 不通过的结果 | 作用 |
|---|---|---|
| 包名 == 当前应用 `packageName` | `ApkInvalid` | 防止把别的应用的 APK 装成「更新」 |
| `versionCode > 当前 versionCode` | `ApkInvalid` | 防止降级/重放安装 |
| 签名证书 SHA-256 集合 == 已安装应用 | `ApkInvalid` | 防止换签名/伪造包；没有 release 私钥无法伪造 |

任何一项失败都只提示「安装包无效」并保留在应用内，不进入系统安装器。
这也是示例应用（`sample`）下载真实 ZhiBox APK 时**必然被拒绝**的原因：包名与签名都不同，
属于预期安全拦截，不是缺陷。

### 1.4 安装交付

- 通过库自带 `FileProvider`（authority `${applicationId}.releasekite.updates`）以
  `content://` 把 APK 交给系统安装器，只暴露 `cacheDir/releasekite/updates/`；
- 不申请额外的存储权限，不写公共目录；
- `REQUEST_INSTALL_PACKAGES` + Android 8+「安装未知应用」由用户显式授权；缺失或未授权时不会崩溃，
  进入 `NeedInstallPermission` 引导并输出 `ReleaseKite` 警告日志；
- 不做静默安装/后台自动安装：始终需要用户在系统安装器确认；
- 通知权限缺失只影响通知可见性（下载/校验/安装继续）；网络状态/前台服务权限缺失时按最小能力降级并
  输出含权限名的警告日志；详细权限表见 [`INTEGRATION.md`](INTEGRATION.md) §5.6 与 README。

## 2. 版本与降级

- 客户端只提示**严格更新**（远端 semver 大于当前）；
- 预发布排序：`x.y.z-beta.N < x.y.z-rc.N < x.y.z`；stable 通道不会拿到 prerelease
  （GitHub `releases/latest` 天然排除 prerelease，Beta 通道由用户显式开启）；
- `versionCode` 必须递增，否则安装前校验拒绝；降级只能卸载重装（系统也会拒绝覆盖降级）；
- `minSupportedVersion` 只影响「是否强制提示」，**不是安全边界**：它来自发布侧元数据，
  被篡改最多让用户少一次强制提示，真正阻止旧版本继续联网/读写的是宿主自己的业务策略。

## 3. 隐私

- 不做遥测、不上报安装 ID/设备信息/使用统计；
- 默认 GitHub 模式网络请求只有：GitHub API 查询、Release 资产下载（含镜像）；对 GitHub 暴露的信息与普通浏览器
  访问相同（IP、User-Agent）；
- 0.9.0 自定义源模式网络请求发往宿主配置的 `UpdateSource`/白名单资产 host（Gitea/Gitee 可选源分别访问其 API 与
  受信资产 host；Gitee 匿名 API 有源站限流）；自定义源与本库均不引入遥测，
  自定义源的请求日志/隐私由宿主负责；库不持久化、不打印 `requestHeadersProvider` 返回的鉴权头；
- `installId` 是本地随机 UUID，仅用于灰度分桶，永不离开设备；
- 更新状态存于两个 SharedPreferences：`releasekite_update`（节流/缓存/线路健康/待安装记录，以及 0.8.0
  起的 `paused_download` 暂停快照，以及 0.14.0 起的 `download_retry` 自动重试计划）与 `releasekite_download_target`（本次下载的 `UpdateInfo` + `workId`
  绑定，用于跨进程恢复下载身份）；这些状态只含公开的 Release 元数据（版本、说明、URL、SHA 等）、本地下载
  进度与重试序号/时间，不含账号、设备标识或用户数据；`download_retry` 损坏或非法时会安全返回 null 并清除；暂停快照对应版本的 `.part`/分片即使超过 7 天也不会被缓存清理
  删除（保留到恢复、切换通道或放弃更新）。示例应用
  `allowBackup=false`；宿主如需备份请排除这两个文件（见 [`INTEGRATION.md`](INTEGRATION.md) §6.3）；
- 通知只包含版本号与状态文案（「发现新版本」/「更新已下载」/「下载已暂停」），不含敏感内容；0.11.0 周期检查通知
  点击只打开宿主 launcher，不携带安装标记/URL/凭据；0.13.0 通知栏暂停/继续动作使用显式广播、`exported=false` 的
  `DownloadControlReceiver`，Intent 只含 `PAUSE_DOWNLOAD`/`RESUME_DOWNLOAD` action，不带配置/URL/token，
  且只在 `ReleaseKite` 已初始化时调用 Manager，不从 Intent 重建配置。0.14.0 冷启动暂停缓冲仅保存在进程内，不新增广播字段、权限或外部请求。
- 0.11.0 后台周期检查由宿主显式启用（`ReleaseKite.schedulePeriodicCheck`），沿用同一 GitHub/Gitea/Gitee/
  自定义 `UpdateSource` 与缓存策略；`autoCheckEnabled=false` 时跳过且不联网；默认仅非计量网络且电量不低
  （`unmeteredOnly=false` 可允许移动网络），不引入新的第三方 SDK/遥测/服务端；周期 Worker 无输入 Data，
  不接收 token，复用进程内全局 manager 与安全的 `SharedPrefsUpdateStore`。

## 4. GitHub 匿名 API 限流

- 客户端**不带 token**，使用 GitHub 匿名 API，限额约 **60 请求/小时/IP**；
- 请求策略已尽量节省配额：冷启动成功后 24h 才再查、失败 1h 退避、手动检查才会绕过；
  同进程内检查任务有代际取消，避免快速连点叠加请求；0.11.0 可选的 WorkManager 周期检查由宿主显式
  设置间隔（最小 15 分钟，默认仅非计量网络+电量不低），系统会合并/延后周期任务；
- 403/429 归类为限流失败（`UpdateFailure.Http(code, rateLimited = true)`），展示可重试提示；
- 不实现 token/代理绕过限流；需要更高频率时应自行实现 `UpdateSource`（例如企业内网版本服务），
  或使用 0.9.0 自定义源模式（其限额/鉴权由宿主或源站负责，默认 GitHub 仍保持匿名 API）。

## 5. 商店合规提醒（重要）

`REQUEST_INSTALL_PACKAGES` 属于敏感权限，Google Play 对「应用自更新」有严格政策：

- **GitHub / 自有渠道侧载分发**：本库的预期场景，可以正常使用；
- **Google Play 分发**：Play 政策限制应用通过自下载 APK 更新自身；应改用
  [Play In-App Updates](https://developer.android.com/guide/playcore/in-app-updates)，
  或在本库中禁用安装链路（只做「发现新版本」跳转 Play 商店）；
- 国内应用商店、企业 MDM 分发请按各自政策评估；上架前应确认权限声明与商店描述一致；
- 不要用本库绕过商店审核更新代码（例如下发未审核功能/动态代码），这违反多数商店政策。

## 6. 已知边界与不做的事

| 项 | 说明 |
|---|---|
| 自定义源信任边界 | 0.9.0 仅替换版本发现/白名单下载通道；`UpdateSource` 与鉴权凭据的信任、保密、刷新由宿主负责，库仍执行 SHA-256 与 APK 安装前校验 |
| 不做增量更新 | APK v2/v3 签名覆盖整文件，应用内无 release 私钥无法重签补丁 |
| 不信任镜像 | 镜像只作为可用性回退，完整性始终由 SHA-256 + 签名保证 |
| 不防「用户主动安装恶意包」 | 系统安装器与用户授权是最终边界；本库只保证不把被篡改/错误的包交给安装器 |
| 不防仓库被完全接管 | 若 GitHub 账号/Release 被攻破，攻击者可发布高 versionCode 的**同签名**恶意包（需要私钥）；应保护仓库与签名密钥 |
| 无遥测 | 灰度覆盖依赖确定性分桶与 0/100 边界验证，不做数据回传 |
| 通知权限被拒 | 下载仍继续；回前台自动续装，不绕过系统权限；通知静默不可见但会写 `POST_NOTIFICATIONS` 警告日志 |
| 权限不足/被宿主移除 | 降级运行不崩溃：安装权限缺失 → `NeedInstallPermission`；网络状态缺失 → 保守按计量网络；FGS 失败 → 无 FGS 下载；均输出 `ReleaseKite` 警告日志，仍由系统权限/用户授权为最终边界 |

## 7. 发布密钥与供应链（Maven Central）

- Maven Central 签名使用专用 GPG 密钥；私钥与 passphrase 仅存放在 GitHub Environment `maven-central`
  的 Secrets（`MAVEN_GPG_PRIVATE_KEY`/`MAVEN_GPG_PASSPHRASE`），不进入仓库、Gradle 属性或日志；
  `MAVEN_CENTRAL_USERNAME`/`MAVEN_CENTRAL_PASSWORD` 使用 Central Portal 用户 Token，不是账号密码；
- 发布 workflow 只在 `release.published` 或明确确认 `PUBLISH` 的 `workflow_dispatch` 下执行，
  权限最小化为 `contents: read`；工作流在发布前校验版本非 `-SNAPSHOT`、release tag 与 `VERSION_NAME` 一致；
- 公钥需上传到 Central 支持的 keyserver 并登记指纹；密钥过期前轮换，撤销/备份证书离线保管；
- Maven Central 已发布 GAV 不可覆盖；脚本检测到部分坐标存在时直接失败，要求提升版本号，
  禁止覆盖或重传半成品。
