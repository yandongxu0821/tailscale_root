# Tailscale Root 适配 TODO

> 内容来源：2026-12-24 在 192.168.10.115:5555 上用 `app/release/app-release.apk`（2.0 / 15）做的全新安装全链路实测，以及 2026-12-25 对 tailscale 1.106.6 二进制登录时序的资料核对。
> 截图证据在 `.screenshots/`（r01~r25 为 release 包实测，01~17 为 debug 包早期实测）。
> 2026-12-25：新增「统一登录与节点配置管理重构」任务块 R1~R8，补充用户实测结论（第二节 2.7）与 `whoami --json` 源码核对；与现有设计冲突的事项已由用户决策，记录见第五节。

## 一、本轮实测记录

### 1.1 环境

- 设备：vivo Y51，Android 5.1.1（SDK 22），armeabi-v7a，SuperSU root，WiFi 192.168.10.115
- 包：`app/release/app-release.apk`，versionName 2.0 / versionCode 15
- 前置：`pm uninstall` + `rm -rf /data/local/tailscale`，确保无二进制残留
- 内置二进制：tailscale / tailscaled 1.106.6（arm）

### 1.2 时间线

| 时间 | 事件 |
|---|---|
| 00:26:05 | 启动 App，SuperSU 连续授权弹窗，需点 2 次“允许”（队列 4→2→0） |
| 00:26:09 | 授权后才开始首启安装 `首次启动：未检测到 tailscale 二进制` |
| 00:26:13 | 取远端版本 1.106.6，开始下载 `tailscale_1.106.6_arm.tgz` |
| 00:27:51 | 下载完成（约 98 秒，约 13MB） |
| 00:27:59 | 解压 + 校验 + 安装成功（首启总耗时 1 分 50 秒） |
| 00:28:46 | 手动开启守护进程，1 秒内 `tailscaled 启动完成` |
| 00:28:5x | 顶部开关连接 → 00:29:44 `PersistentSu 超时`，BackendState=NeedsLogin，AuthURL 已生成 |
| 00:31:11 | up_options 默认参数执行 → 约 30 秒后 `执行失败 / PersistentSu 超时` |
| 00:34:37→00:34:39 | 守护进程“启动后立刻被停止”，UI 开关仍显示 ON，实际无进程 |
| 00:37:40 | up_options 勾“重置”执行 → 同样超时失败 |
| 00:38:1x | `status` 文本显示 `Log in at: https://login.tailscale.com/a/...` |

### 1.3 观察到的问题

**首启 / 安装**

1. 首启必须先手动授权 root，且会连续弹多次 su 授权；未授权时界面只显示“未连接/未分配/守护进程未运行”，没有“需要 root”提示。
2. 二进制安装全程静默：首页、网络页都没有进度；安装完成后若页面不重进，版本行仍显示“未安装”（实测 00:19:47 装好，00:20 仍显示未安装）。
3. 安装未完成时点“运行守护进程”，6 秒后失败，结果只有“失败 / 无输出”。
4. `/data/local/tailscale` 的二进制不随 App 卸载清除，版本判断依赖它，容易造成“以为全新安装其实跳过安装”。

**守护进程**

5. 网络页守护进程开关有并发竞态：实测启动 2 秒后被自动停止，UI 仍显示开启（`pidof tailscaled` 为空），需手动再点一次恢复。
6. 重进页面时版本行会短暂显示“当前版本：未知”。

**连接 / 登录**

7. 未登录时 `tailscale up` 会阻塞等待登录（`--timeout` 默认 0s = 永久），被 PersistentSu 的 30s 命令帧超时打断，UI 只得到 `PersistentSu 超时`；顶部开关在 3 秒轮询里被弹回“未连接”，表现为“点了没反应，30 秒后失败”。
8. 登录 URL 被丢弃：`status --json` 里有 `AuthURL`，但连接流程不展示、不打开浏览器；唯一入口是 首页 → 诊断信息 的 status 文本（`Log in at: ...`），不可点击。
9. 每次重试 `up` 都会生成新的 AuthURL（nonce 变化），旧链接可能失效，而 App 从不展示任何一个。
10. 超时后 `WantRunning=true` 已写入 prefs，且被 PersistentSu 杀掉的 `tailscale up` 进程会残留（实测同时存在 3 个孤儿进程），daemon 侧仍在等待登录。
11. 首次运行时主路由表缺少默认路由（daemon 日志 `defaultRoute=` 空），controlplane 解析/拨号全部 `network is unreachable`，表现同样是“超时”；第二次运行 `defaultRoute=wlan0` 时才拿到 AuthURL。用户无法从 UI 区分“未登录”和“路由不通”。
12. 节点未设置 hostname 时以 `localhost` 注册（诊断信息 `HostName=localhost`），页面无提示。

**up_options**

13. daemon 未运行时回填静默失败：页面变“全空 + 接受 DNS 关闭”，无任何提示；此时执行会用空值覆盖线上配置（实测命令 `--accept-dns=false` 且无 `--login-server`）。
14. 默认参数与“重置”都会因等待登录而超时失败（`up --reset` 也会拉起连接等登录），未登录状态下该页没有一次能成功。
15. “超时(timeout)”是自由文本且无单位提示，`up` 需要 `30s` 这类 duration（默认 0s 永久等待），填 `30` 会解析失败。
16. 页面只覆盖部分 flag，缺 `--snat-subnet-routes`、`--stateful-filtering`、`--netfilter-mode`、`--report-posture`、`--operator` 等；而 `up` 带 flag 时要求“完整设置集”，未指定的非默认项会直接报错。
17. 执行时看不到最终命令（只写日志页），执行中只有“执行中…”无耗时/进度，结果只显示一句超时、无 stderr、无登录链接；输入框在执行中仍可编辑；结果区在页面底部，容易不在视野内。
18. 代码里 auth-key 路径拼的是 `--authkey=`，而 1.106.6 的 flag 定义只有 `--auth-key`（v1.106.6 源码确认无 `authkey` 别名），该路径预计直接报 flag 未定义，需实测确认。

## 二、tailscale 二进制登录时序（资料结论）

依据：`tailscale up --help`（1.106.6 实测）、v1.106.6 源码 `cmd/tailscale/cli/up.go`、官方 CLI 文档。

### 2.1 up 的语义

- `tailscale up` = 连接并把 `WantRunning` 置为 true；**需要认证时会触发交互式登录**。
- 不带任何 flag 时只“上线”，不改设置；一旦带 flag，就必须给出完整设置集，否则报错（除非 `--reset`）。`--auth-key`、`--force-reauth`、`--qr` 不算设置项，可单独附带。
- `--timeout=<duration>` 控制等待 tailscaled 进入 `Running` 的最长时间，**默认 0s = 永久阻塞**。超时后进程非 0 退出，但 prefs 里的 `WantRunning=true` 已生效。
- 登录完成后 up 立即返回；也就是说同一个命令既可能是“几十毫秒”（已登录），也可能是“无限等待”（未登录）。

### 2.2 状态机（status --json 的 BackendState）

`NoState → Stopped ↔ Starting → NeedsLogin → (NeedsMachineAuth) → Running`

- `NeedsLogin`：需要登录，`AuthURL` 由控制平面下发后才有值（刚进入该状态时可能为空，需轮询）。
- `NeedsMachineAuth`：已完成账号登录，但设备等待管理员在控制台批准。
- `Running`：已上线，`Self.Online`、`TailscaleIPs` 有值。
- `Stopped`：`WantRunning=false`（`tailscale down` 之后）。
- `InUseOtherUser`：被其他用户/前端占用。

### 2.3 登录 URL 的产生与刷新

- `up`/`login` 触发交互式登录时，控制面返回 `AuthURL`（形如 `https://login.tailscale.com/a/<nonce>`），同时在 `status --json` 的 `AuthURL`、`status` 文本的 `Log in at:` 中出现。
- 每次重新触发登录都会生成新 URL（实测 nonce 变化），因此**登录等待期间不要重复执行 up**，否则可能让用户手上的链接失效。
- `--qr` / `--qr-format` 可把同一个 URL 渲染成二维码；`--json` 时 `QR` 字段是 base64 PNG data URL。
- `tailscale logout` 清除 node key，回到 `NeedsLogin`；`--force-reauth` 强制重新认证。

### 2.4 `--json` 的两段输出（最佳适配点）

官方源码注释（v1.106.6 up.go）：

- 运行时**先输出一段**包含 `AuthURL`、`QR`、`BackendState`（通常是 NeedsLogin）的 JSON；
- 用户完成认证后**再输出第二段**，不再包含 AuthURL，用 `BackendState` / `Error` 给出结果（例如 Running 或 NeedsMachineAuth）。

也就是说：`up --json --timeout=Ns` 可以在不解析人类可读文本的前提下同时拿到“登录链接”和“最终结果”，但两段之间有任意长的间隔，**必须流式读取或后台执行 + 轮询 status**，不能当成一次短命令。

### 2.5 其他命令

- `tailscale login`：只登录/切换账号，不改设置，同样会阻塞等待登录（无 `--json`）。
- `tailscale down`：断开（WantRunning=false），回到 Stopped。
- `tailscale set`：只改设置不改变连接意图，适合做“保存设置但不连接”。
- `tailscale status --json`：可轮询拿到 `BackendState`、`AuthURL`、`Self`、`TailscaleIPs`、`Health` 等，是替代 watch 的最低成本方案。

### 2.6 对 App 的直接结论

1. 连接动作不能按“普通命令”处理：要么显式 `--timeout`，要么后台执行，绝不能让 PersistentSu 的 30s 帧超时来决定登录结果。
2. 登录链接必须主动获取：优先解析 `up --json` 第一段，其次轮询 `status --json` 的 `AuthURL`，两者都在 daemon 侧保留。
3. `NeedsMachineAuth` 是终态之一，要提示“等待管理员批准”，不能当作失败重试。
4. 登录等待期间不要重复触发 `up`；用户点重试前先检查是否已有 AuthURL。
5. 控制面不可达时表现为 `NeedsLogin` + `AuthURL` 为空，需要结合 daemon 日志（DNS/ENETUNREACH）归类为网络问题，而不是“登录失败”。

### 2.7 用户实测结论（2026-12-25，1.106.6）

- `tailscale login --qr --hostname=vivo-y51-2` 可以触发登录和重新认证。
- 同一 Tailnet 中重复认证**不会创建新节点**，只是更新当前客户端的认证状态。
- 登录命令可输出认证 URL 和 ASCII 二维码；二维码编码的内容就是认证 URL，可由另一台设备扫码后在浏览器完成授权。
- 认证 URL 与二维码具有时效性，不应持久化。
- 本次重构不涉及多实例运行、节点身份复制或主动重建节点身份，不扩展该范围。

## 三、适配方案 TODO

### 0. 统一 UpConfig 配置对象（所有 up 调用的基础设计）

动机：`up` 既是登录命令又是配置命令，且带 flag 时必须给出完整设置集；目前“顶部开关连接”“up_options”“auth-key 登录”各自拼命令，才会出现空值覆盖、缺项报错、首次登录无参数等问题。

方案：

- 在应用私有目录维护一个配置对象（如 `filesDir/tailscale/up_config.json`），作为唯一配置事实来源，字段与 `tailscale debug prefs` 对齐：`ControlURL`、`CorpDNS`、`RouteAll`、`Hostname`、`AdvertiseRoutes`、`AdvertiseTags`、`AppConnector.Advertise`、`ShieldsUp`、`RunSSH`、`ExitNodeAllowLANAccess`、`ExitNodeIP/ID`、`NoSNAT`、`NoStatefulFiltering`、`NetfilterMode`、`PostureChecking`、`AcceptRisk` 等。
- 更新时机：进入连接/up_options 前从 `get --json` 拉取，并用 `debug prefs` 补齐 `ControlURL`、`AdvertiseTags`、`WantRunning`（get 不含这些字段）后合并；用户编辑先写本地对象；执行成功后用服务端实际生效值回写；需要时可定期（每次连接前）刷新。
- **所有 `up` 调用统一由一个 builder 从该对象生成完整命令**：首次登录、顶部开关连接、up_options 执行、auth-key 登录都走同一路径，再附加一次性参数 `--json --timeout`。
- 一次性参数（`--auth-key`、`--force-reauth`、`--qr`、`--json`、`--timeout`、`--reset`）不属于 prefs，不进配置对象；auth-key 属敏感信息，不入库。
- 读取失败（daemon 未运行/超时）时不允许拿空对象当默认值执行，必须走“读取失败”分支（与 P1-7 的回填守卫一致）。
- 字段映射注意：`AdvertiseRoutes` 含 `0.0.0.0/0`、`::/0` 等价于 `--advertise-exit-node`；`--exit-node-allow-lan-access` 依赖 `--exit-node`；`--reset` 表示“未指定项回默认”，与“从对象生成完整命令”互斥，需单独定义语义。
- flag 集随 tailscale 版本变化，builder 按当前二进制版本裁剪，升级二进制时同步更新字段。

### 0.1 CLI 调用统一 `--json` 与结构化解析

原则：凡支持 `--json` 的子命令一律加 `--json`，输出解析成数据类，不再用正则/字符串匹配人类可读文本（目前首页诊断、版本行、up_options 回填都依赖文本输出）。

- `tailscale up --json`：两段 JSON——第一段 `AuthURL`/`QR`/`BackendState`，第二段 `BackendState`/`Error`，分别驱动登录弹窗与最终结果。
- `tailscale status --json`：解析 `BackendState`、`AuthURL`、`Self`、`TailscaleIPs`、`Peer`、`Health`，用于状态轮询、登录链接兜底、首页设备列表与诊断信息。
- `tailscale get --json`（prefs 读取，**1.106.6 已实测存在，退出码 0**）：作为 UpConfig 的主要同步来源，字段名与 up 的 flag 一一对应。实测输出含 `accept-dns`、`accept-routes`、`advertise-connector`、`advertise-exit-node`、`advertise-routes`、`auto-update`、`exit-node`、`exit-node-allow-lan-access`、`hostname`、`netfilter-mode`、`nickname`、`operator`、`relay-server-port`、`relay-server-static-endpoints`、`report-posture`、`shields-up`、`snat-subnet-routes`、`ssh`、`stateful-filtering`、`update-check`、`webclient`。**注意缺项**：没有 `login-server`(ControlURL)、`advertise-tags`、`WantRunning`，这些仍需 `debug prefs` 补齐，两者合并后才构成完整 UpConfig。
- `tailscale version --json`（**1.106.6 已实测存在**）：安装校验与版本行展示改为解析 `majorMinorPatch`、`short`、`long`、`gitCommit`、`cap`，不再按行切文本。
- 集中解析层：定义 `UpOutput`、`Status`、`Prefs`、`Version` 等数据类与统一解析入口，命令执行和 UI 分离；解析失败归类为“输出格式不兼容/版本差异”，要显式提示，不能静默当空值（与 UpConfig 读取失败同一约束）。
- `tailscale whoami --json`：v1.106.6 源码确认有 `--json`（设备实测待做）。其实现先取 `StatusWithoutPeers`，**没有 TailscaleIPs 时直接报错**（`no current Tailscale IP address; state: ...`），即 NeedsLogin/未分配 IP 阶段不可用；节点身份展示优先用 `status --json` 的 `Self`、`CurrentTailnet`、`User`，whoami 只在 Running 后补充，不要为了拿身份多调一次命令。
- 所有命令分别处理 stdout、stderr 与进程退出码；不支持 JSON 的命令以退出码判断结果，必要时再解析文本；JSON 字段一律可选解析，缺字段按“未知/版本差异”处理，不视为空配置。
- 不为 JSON 化增加不必要的 CLI 调用：`status --json` 轮询只用于认证等待等必要场景，版本/配置读取复用已有调用结果。
- 已实测（2026-12-25，1.106.6）：`get --json`、`version --json` 均可用且退出码 0；剩余待实测：`up --json` 两段输出的分隔形式（JSON 流还是逐行），以决定读取实现。

### R. 统一登录与节点配置管理重构（2026-12-25 新增主任务）

目标：首次登录、已有节点修改配置、强制重新认证整合到同一个登录/配置页面；日常节点管理尽量用原生 UI 完成、减少 CLI 调用；三种场景统一用 `tailscale up` 提交**完整目标配置**。

- **R1 CLI 行为验证（前置，阻塞 R3/R4）**
  - `up --json` 三种场景实测：首次登录、已 Running 仅修改配置、`--force-reauth` 重新认证；各自是否返回 AuthURL、第二段结果字段是否与源码注释一致。
  - `up --json` 两段输出的分隔形式（JSON 流/逐行），决定流式读取实现。
  - 认证等待期间子进程生命周期：PersistentSu 杀 shell 后 up 是否继续、AuthURL 是否仍有效、孤儿进程如何收敛。
  - `up --force-reauth` 在已 Running 节点上是否只更新认证状态、不新建节点（与 2.7 的 login 实测对齐）。
  - `whoami --json` 设备实测（Running 与 NeedsLogin 两种状态）。
  - 现有 `--authkey` 是否直接报 flag 未定义（仅当保留 auth-key 入口，见第五节）。
  - 以上结论按二进制版本记录，不假定跨版本字段一致。
- **R2 UpConfig 配置对象落地（合并原 P1-7 回填守卫、P1-8 参数完整性）**：按第 0 节实现私有目录配置对象与统一 builder；`get --json` 为主、`debug prefs` 补齐 ControlURL/AdvertiseTags/WantRunning；提交内容 = 当前配置 + 页面修改后的**完整目标配置**，绝不只提交本次改动的参数；读取失败禁止执行。
- **R3 统一登录/配置页面（合并原 P1-9 执行体验）**
  - 展示当前节点身份（`status --json` 的 Self/CurrentTailnet/User，Running 后可补充 `whoami --json`）、连接状态与已有配置。
  - 可编辑节点名称、DNS、路由接收、Exit Node 等；编辑先写 UpConfig。
  - 操作分「提交配置」（up + 完整目标配置）与「强制重新认证」（up --force-reauth + 完整目标配置，二次确认）；普通提交绝不携带 --force-reauth；首次登录与修改配置共用「提交配置」入口。
  - 执行中禁用输入、显示耗时、结果含退出码/stderr、自动滚动到结果区。
  - 控件决策（2026-12-25 已确定，详见第五节）：移除 `--qr` 开关，只保留提示“需要终端 ASCII 二维码时可自行执行 `tailscale up --qr`”；不对用户显示 `--json` 参数，后台命令自动附加；`--reset` 不再是参数开关，改为与「执行」平行的独立「重置」按钮，醒目警告样式 + 二次确认（语义为恢复默认配置并提交，实现随 R2 统一 builder 确定）；auth-key 保留，认证方式自动探测见 R4。
- **R4 认证等待与二维码（合并原 P0-4 连接流程、P0-5 登录态处理）**
  - `up --json --timeout=<可配>` 后台执行，认证等待期间保持必要子进程运行，不依赖 PersistentSu 30s 帧。
  - 从第一段 JSON 取 AuthURL（兜底 `status --json`），UI 同时提供**自绘二维码**与可复制 URL；二维码由 App 用二维码库生成（需新增依赖，兼容 Android 5.1），不使用 CLI 的 ASCII 二维码，也不依赖 CLI 返回 PNG/Base64。
  - 本机认证：Android Intent 打开浏览器访问 AuthURL；外部认证：另一台设备扫码，目标手机无需开浏览器。
  - 结果判定：结构化输出 + `status --json` 轮询（仅认证等待期间），覆盖 Running、NeedsMachineAuth、失败、取消、超时、URL 过期；认证等待期间不重复触发 up。
  - 认证方式自动探测：已配置 auth-key 时走 `up --auth-key` 非交互登录（不弹二维码/浏览器），否则走浏览器/扫码交互认证；auth-key 登录失败要展示二进制原始错误、可重试、可切换回交互认证，不能静默重试或卡死。
- **R5 认证信息安全**：AuthURL 与二维码只在当前认证流程的内存中临时使用，不持久化、不写普通日志；改造 DaemonManager 与 up_options 现有的命令/输出日志，对 AuthURL 脱敏或跳过；日志导出入口同步检查。
- **R6 结构化解析层**：按第 0.1 节实现 UpOutput/Status/Prefs/Version/Whoami 数据类，stdout/stderr/退出码分流，字段兼容与显式报错。
- **R7 旧入口收口**：`DaemonManager.tailscaleUp` 改为统一 builder + `--json --timeout`（含 `--authkey` 修正）；顶部开关保留连接/断开，**未登录时点击跳转到登录选项页**，不再直接发起会超时的 up。
- **R8 回归验证**：按第四节清单全链路回归（原 P2-10）。

依赖：R6 是 R2/R4 的基础；R1 阻塞 R3/R4；R2 可与 R1 并行，但 R3 依赖 R2；R5 随 R4 交付。

### P0（先做，决定能否走通首次登录）

1. **首启授权与安装可见化**：启动时单次探测 root，未授权弹说明 + 重试；PersistentSu 只 fork 一次，避免授权队列；安装状态机（未安装/下载中百分比/校验中/完成/失败+重试）在首页与网络页展示，安装完成回调自动刷新版本号；版本解析改用 `version --json`（已实测，取 `short`/`long`，见第 0.1 节）。
2. **网络页开关去竞态**：刷新单飞化、操作期间禁用、操作后按真实 pid 回写，消除“刚启动就被停/开关显示开但无进程”。
3. **守护进程启动前置校验与失败归类**：校验二进制存在、主路由表默认路由存在；把 `ENETUNREACH`、连接拒绝、超时映射成可读原因，并提供“安装二进制 / 修复网关”动作。
4. **连接流程按二进制时序改造**（并入 R4/R7）：`up --json --timeout=<可配，默认 120s>` 后台执行（写入临时文件或独立长超时帧），解析第一段 AuthURL 弹窗（复制/浏览器打开/可选二维码），同时轮询 `status --json` 判定 Running（只解析结构化字段，不匹配文本）；不依赖 PersistentSu 30s 帧。**首次登录也从 UpConfig 对象生成完整命令**（见第 0 节），不再是无参数的裸 `up`。
5. **登录态与终态处理**（并入 R4）：
   - `NeedsLogin` + AuthURL 有值 → 展示登录弹窗，期间禁止重复 up；
   - AuthURL 长时间为空 → 归类为控制面不可达，提示检查网关/网络诊断；
   - `NeedsMachineAuth` → 提示等待管理员批准，停止重试；
   - 清理残留 `tailscale up` 进程（记录 PID 或统一 `pkill -f "tailscale.* up"`）。
6. **auth-key 路径修正与验证**（已决定保留 auth-key，并入 R1/R4/R7）：改为 `--auth-key=<key>`（1.106.6 只定义该 flag），并在设备上实测原 `--authkey` 是否直接报错；auth-key 流程用 `--json --timeout` 拿第二段结果即可，不进入登录弹窗。

### P1（up_options 正确性）

7. **回填守卫**（并入 R2）：增加“读取中/读取失败”状态；失败时禁用执行并提示“请先启动守护进程”，禁止用空值当默认下发。
8. **参数完整性（由 UpConfig 对象统一生成）**（并入 R2）：所有入口共用第 0 节的配置对象与 builder，补齐 `--snat-subnet-routes`、`--stateful-filtering`、`--netfilter-mode`、`--report-posture`、`--accept-risk` 等字段——这些在 `get --json` 里都有同名 key，可直接映射；hostname 为空时提示会注册为 `localhost`；执行前可查看最终命令。
9. **timeout 输入与执行体验**（并入 R3）：仅数字 + “秒”后缀，自动拼 `Ns`，给出默认值；执行中禁用全部输入、显示已用时长、自动滚动到结果区；结果含 stderr/退出码，并同步写日志页、支持复制。

### P2（收尾）

10. **回归验证与文档维护**：改完后在 192.168.10.115:5555 按“全新安装 → 授权 → 装二进制 → 启守护进程 → 连接 → 登录 → up_options”全链路回归；更新本文件。
11. **后续候选：auth-key 安全传输**：设计把 auth-key 从管理设备传到 App 的方式（如一次性二维码、剪贴板、文件导入），避免手输长密钥；属于后续增强，不阻塞 R1~R8，且遵循 auth-key 不落盘的约束。

## 四、回归验证清单

- [ ] 全新安装后未授权时，界面明确提示需要 root，授权后自动继续安装
- [ ] 安装过程有进度，完成后两处版本号自动刷新为 1.106.6
- [ ] 安装中/未安装时点“运行守护进程”，提示原因而不是“无输出”
- [ ] 守护进程开关连续快速点击不再出现“启动即停/UI 与实际不一致”
- [ ] 无默认路由时连接给出“网关/路由”类提示，而不是超时
- [ ] 首次连接 3 秒内弹出登录链接，可复制、可打开浏览器
- [ ] 登录过程中不重复触发 up，已有链接不被刷新失效
- [ ] 在浏览器完成登录后，App 自动切到 Running（无需手动重连）
- [ ] NeedsMachineAuth 场景提示等待管理员批准
- [ ] auth-key 方式可一次成功，失败时给出二进制原始错误
- [ ] 首次登录、顶部开关连接、up_options、auth-key 四种入口的命令都由同一 UpConfig 对象生成
- [ ] 首页/网络页/up_options 不再依赖 status、version、prefs 的文本解析，字段全部来自 JSON 数据类
- [ ] JSON 解析失败（版本差异）有显式提示，不会被当成空配置或“未连接”
- [ ] UpConfig 合并 `get --json` 与 `debug prefs` 后，`login-server`、`advertise-tags` 等 get 缺失字段不丢失
- [ ] UpConfig 读取失败/为空时不会执行 up，更不会用空值覆盖线上配置
- [ ] daemon 停止时 up_options 显示“读取失败”，执行按钮禁用
- [ ] up_options 执行完能看到最终命令、退出码、stderr 与登录链接
- [ ] timeout 输入 `30` 被当作 30 秒，非法输入即时提示
- [ ] “重置”不再是无提示的 30 秒超时失败
- [ ] 统一页面「提交配置」绝不携带 --force-reauth，「强制重新认证」是独立操作且有二次确认
- [ ] 修改已有节点配置时不丢字段、不触发重新认证、不新建节点
- [ ] 二维码由 App 根据 AuthURL 自绘，本机浏览器与外部设备扫码两条认证路径都可用
- [ ] 认证 URL 与二维码不出现在 app.log、日志导出和任何持久化存储中
- [ ] 认证取消、超时、URL 过期都有明确提示且可重新发起
- [ ] NeedsLogin 状态下不调用 whoami，身份展示来自 status --json
- [ ] 页面不再出现 qr/json 参数开关，二维码区域仅保留 CLI 提示文案
- [ ] 「重置」是与执行平行的独立醒目按钮且有二次确认，不会被误当普通提交
- [ ] 配置 auth-key 时自动走非交互登录，失败展示原始错误并可切换交互认证
- [ ] 未登录时点顶部开关跳转登录选项页，而不是 30 秒超时

## 五、冲突事项决策记录（2026-12-25 已决定）

1. **qr 开关 → 移除**。页面不再提供 `--qr` 开关，只在二维码区域留一条提示：“需要终端 ASCII 二维码时，可自行在 root shell 执行 `tailscale up --qr`”。App 展示的二维码一律根据 AuthURL 自绘。
2. **json 参数 → 不对用户显示**。UI 移除 `--json` 开关；支持的命令在后台执行时由 App 自动附加 `--json`，仅用于解析结构化数据。
3. **reset → 移除参数开关，改为独立按钮**。改为与「执行」平行的「重置」按钮，醒目警告样式 + 二次确认，语义为恢复默认配置并提交（实现随 R2 统一 builder 确定），避免被误当普通提交。
4. **auth-key → 保留并自动探测**。已配置 auth-key 就走 `up --auth-key` 非交互登录，否则走浏览器/扫码；登录失败必须处理（展示原始错误、可重试、可切换认证方式）。后续增强：auth-key 从管理设备安全传输到 App（见 P2-11）。
5. **顶部开关 → 保留连接/断开**。登录与配置保持在独立页面；**未登录时点击顶部开关跳转到登录选项页**，不再直接发起会超时的 up。
6. **认证 URL 日志脱敏**：按 R5 执行（现有 DaemonManager/up_options 会把 up 输出写进 app.log，需对 AuthURL 脱敏），无需进一步决策。

## 六、参考

- `tailscale up` 参考：https://tailscale.com/docs/reference/tailscale-cli/up
- Tailscale CLI 总览：https://tailscale.com/docs/reference/tailscale-cli
- v1.106.6 源码 `cmd/tailscale/cli/up.go`：https://github.com/tailscale/tailscale/blob/v1.106.6/cmd/tailscale/cli/up.go
- 快速账号切换（login 语义）：https://tailscale.com/docs/features/client/fast-user-switching
