# Tailscale Root 适配 TODO

> 内容来源：2026-12-24 在 192.168.10.115:5555 上用 `app/release/app-release.apk`（2.0 / 15）做的全新安装全链路实测，以及 2026-12-25 对 tailscale 1.106.6 二进制登录时序的资料核对。
> 截图证据在 `.screenshots/`（r01~r25 为 release 包实测，01~17 为 debug 包早期实测）。
> 2026-12-25：新增「统一登录与节点配置管理重构」任务块 R1~R8，补充用户实测结论（第二节 2.7）与 `whoami --json` 源码核对；与现有设计冲突的事项已由用户决策，记录见第五节。
> 2026-12-26：登录链路（UpConfig / up --json 流式 / AuthURL + ZXing 图形二维码 / auth-key / reset / 取消）在 MuMu（Android 15）打通，新增「清除部署」与控件中间态；本轮结论见 1.4，完成状态见 R1~R8、P0~P2，下一步见第七节。
> 2027-01-02：在 vivo Y51t L（Android 5.1.1）上做了“关闭 app 全部路由动作 + 重启 + 手动连 BT PAN”的纯系统基线采集，得出多网卡默认路由的适配结论并落地到 2.1-beta5，见第八节。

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

### 1.4 2026-12-26 MuMu 实测（Android 15 / API 35 / x86_64，1.106.6）

环境：MuMu 模拟器，`127.0.0.1:5555`，KernelSU root；测试机为多显示器自由窗口，应用窗口所在 display 会变（15→16→17→18），`input -d` 与 `uiautomator dump` 需跟随。

- **首次登录链路打通**：UpConfig 正确回填；`up --json --timeout` 第一段拿到 AuthURL，UI 同时显示链接与图形二维码；浏览器打开认证页并完成授权后自动进入 `Running`（Tailnet `sharinghub.cn`，IP `100.95.129.38`）。
- **取消**：取消后 `tailscale up` 子进程退出、daemon 保持运行、无残留进程。
- **auth-key**：`--auth-key=<key>`（非 `--authkey`）可用，2 秒内进入 `Running`，同节点同 IP，不新建节点。
- **reset**：`up --reset` 退出码 0，prefs 回默认（ControlURL 回官方、`CorpDNS=true`、`RouteAll=false` 等），副作用是 `Hostname` 被清空→注册为 `localhost`。
- **whoami --json**：Running 状态下可用；未实现接入 UI（身份展示仍来自 `status --json` 的 Self）。
- **未触发**：`NeedsMachineAuth`（该 Tailnet 直接批准）、`--force-reauth` 真机验证、AuthURL 过期。
- **环境修复**：为 x86_64 MuMu 补主路由表默认路由与 `/etc/resolv.conf`，否则控制面 `network is unreachable`（与 1.3 第 11 条同源）。
- **图形二维码**：改为 ZXing Core 3.3.0（`QRCodeWriter → BitMatrix → Bitmap → ImageView`），静区 4 模块；截图用 ZXing 解码结果与界面链接完全一致，二维码区域仅纯黑/纯白两色。**API 17 扫码识别未验证**（x86 API 17 无可用 tailscale 二进制，AOSP 4.2 镜像 `su` 受限）。
- **新增功能（已完成并验证）**：
  - 「清除部署」：停止 daemon、删 `/data/local/tailscale`、删本地 UpConfig 与下载缓存、写入跳过标记；冷启动不再自动安装；手动「安装 / 更新」成功后自动恢复自动安装。
  - 中间态：安装/清除期间两个部署按钮禁用；守护进程开关启动/停止期间禁用；顶部连接开关连接/断开期间禁用并显示“连接中…/断开中…”。
- **观测问题**：一次「安装 / 更新」以“下载失败”结束（公网下载 37.8MB 后失败），无重试与断点，见下一步计划。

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

- **R1 CLI 行为验证（前置，阻塞 R3/R4）** — 状态：基本完成（2026-12-26，1.106.6 / Android 15）
  - [x] `up --json` 首次登录：第一段返回 AuthURL/QR/BackendState，认证完成后第二段返回 Running。
  - [x] `up --json` 已 Running 仅修改配置：退出码 0 且**无任何 JSON 输出**（runner 已放宽为“退出码 0 且无输出”不算解析失败）。
  - [ ] `up --force-reauth` 重新认证：未实测。
  - [x] 两段输出分隔形式：逐行 JSON，`UpJsonStreamParser` 按花括号深度流式切分（兼容格式化多行）。
  - [x] 认证等待期间子进程生命周期：改用独立流式 root 进程 + PID 取消；取消后 up 退出、daemon 保持、无孤儿进程。
  - [x] `whoami --json`：Running 下可用；NeedsLogin 下按源码会报“no current Tailscale IP”，判断成立。
  - [ ] 原 `--authkey` 是否直接报 flag 未定义：未实测（已统一改为 `--auth-key` 并验证可用）。
  - [x] 结论按二进制版本记录（1.106.6）。
- **R2 UpConfig 配置对象落地（合并原 P1-7 回填守卫、P1-8 参数完整性）** — ✅ 已完成（2026-12-26）：`UpConfigStore` 以 `get --json` 为主、`debug prefs` 补齐 ControlURL/AdvertiseTags，落盘 `files/tailscale/up_config.json`；读取失败直接抛错，页面显示“读取失败”并禁用执行；提交内容为完整目标配置。
- **R3 统一登录/配置页面（合并原 P1-9 执行体验）** — ✅ 已完成（2026-12-26）：同一页面展示节点身份与配置，提供「提交配置」「强制重新认证」（二次确认）「重置」（独立醒目按钮 + 确认）「取消执行」；执行中禁用输入、显示结果含退出码/stderr、自动刷新状态。
- **R4 认证等待与二维码（合并原 P0-4 连接流程、P0-5 登录态处理）** — ✅ 已完成（2026-12-26）：`up --json --timeout` 独立流式执行；AuthURL 取自第一段并兜底 `status --json` 轮询；二维码用 **ZXing Core 3.3.0** 由 AuthURL 自绘（非 CLI ASCII）；取消/超时/NeedsMachineAuth 均有分支；认证等待期间不重复触发 up。
- **R5 认证信息安全** — ✅ 已完成（2026-12-26）：AuthURL 与 auth-key 在日志中脱敏（实测 `app.log` 无链接、无密钥），仅存在于当前流程内存。
- **R6 结构化解析层** — ⚠️ 部分完成：`TailscaleStatus`/`TailscaleUpOutput`/`UpJsonStreamParser`/`UpConfigStore` 已落地；**`version --json` 尚未接入**（版本行仍读文本），`whoami --json` 未接入 UI。
- **R7 旧入口收口** — ✅ 已完成（2026-12-26）：所有 up 调用统一走 `TailscaleUpCommand` + `TailscaleUpRunner`；未登录时点顶部开关跳转登录配置页。
- **R8 回归验证** — ⚠️ 部分完成：首登、改配置、auth-key、reset、取消、清除部署、中间态均已在 MuMu 实测；`--force-reauth`、`NeedsMachineAuth`、AuthURL 过期、API 17 仍未覆盖。

依赖：R6 是 R2/R4 的基础；R1 阻塞 R3/R4；R2 可与 R1 并行，但 R3 依赖 R2；R5 随 R4 交付。

### P0（先做，决定能否走通首次登录）

1. **首启授权与安装可见化**（⏳ 未完成）：启动时单次探测 root，未授权弹说明 + 重试；PersistentSu 只 fork 一次，避免授权队列；安装状态机（未安装/下载中百分比/校验中/完成/失败+重试）在首页与网络页展示，安装完成回调自动刷新版本号；版本解析改用 `version --json`（已实测，取 `short`/`long`，见第 0.1 节）。
2. **网络页开关去竞态**（✅ 已完成 2026-12-26）：刷新单飞化、操作期间禁用（新增中间态）、操作后按真实 pid 回写，消除“刚启动就被停/开关显示开但无进程”。
3. **守护进程启动前置校验与失败归类**（⏳ 部分）：二进制缺失已有基本失败结果；主路由表默认路由校验、`ENETUNREACH`/连接拒绝/超时的可读归类与“安装二进制 / 修复网关”动作尚未实现。
4. **连接流程按二进制时序改造**（并入 R4/R7）— ✅ 已完成（2026-12-26）。首次登录也从 UpConfig 对象生成完整命令。
5. **登录态与终态处理**（并入 R4）— ✅ 已完成：NeedsLogin + AuthURL 展示、NeedsMachineAuth 提示、取消/超时分支、无残留 up 进程。
6. **auth-key 路径修正与验证**（并入 R1/R4/R7）— ✅ 已完成：统一使用 `--auth-key=<key>`，设备实测可用；流程走 `--json` 第二段结果，不进入登录弹窗。

### P1（up_options 正确性）

7. **回填守卫**（并入 R2）— ✅ 已完成：读取中/读取失败显式提示，失败禁用执行。
8. **参数完整性（由 UpConfig 对象统一生成）**（并入 R2）— ✅ 已完成：所有入口共用 UpConfig builder，`snat-subnet-routes`、`stateful-filtering`、`netfilter-mode`、`report-posture` 等字段已映射；hostname 为空提示仍缺。
9. **timeout 输入与执行体验**（并入 R3）— ✅ 已完成：秒数输入自动拼 `Ns`，执行中禁用输入、结果含 stderr/退出码。

### P2（收尾）

10. **回归验证与文档维护**（⚠️ 部分）：已在 MuMu（Android 15）与 vivo Y51（Android 5.1）覆盖主链路；剩余项见第七节。
11. **后续候选：auth-key 安全传输**（⏳ 未做）：设计把 auth-key 从管理设备传到 App 的方式（如一次性二维码、剪贴板、文件导入），避免手输长密钥；属于后续增强，不阻塞 R1~R8，且遵循 auth-key 不落盘的约束。

## 四、回归验证清单

- [ ] 全新安装后未授权时，界面明确提示需要 root，授权后自动继续安装
- [ ] 安装过程有进度，完成后两处版本号自动刷新为 1.106.6
- [ ] 安装中/未安装时点“运行守护进程”，提示原因而不是“无输出”
- [x] 守护进程开关连续快速点击不再出现“启动即停/UI 与实际不一致”（2026-12-26：中间态禁用 + 操作后按真实 pid 回写）
- [ ] 无默认路由时连接给出“网关/路由”类提示，而不是超时
- [x] 首次连接即可拿到登录链接，可复制、可打开浏览器（2026-12-26）
- [x] 登录过程中不重复触发 up，已有链接不被刷新失效
- [x] 在浏览器完成登录后，App 自动切到 Running（无需手动重连）
- [ ] NeedsMachineAuth 场景提示等待管理员批准（实现已有，未在真实 tailnet 触发）
- [x] auth-key 方式可一次成功（2026-12-26，2 秒进入 Running）
- [x] 首次登录、顶部开关连接、up_options、auth-key 四种入口的命令都由同一 UpConfig 对象生成
- [ ] 首页/网络页/up_options 不再依赖 status、version、prefs 的文本解析（**version 仍为文本解析**，其余已 JSON 化）
- [x] JSON 解析失败（版本差异）有显式提示，不会被当成空配置或“未连接”
- [x] UpConfig 合并 `get --json` 与 `debug prefs` 后，`login-server`、`advertise-tags` 等 get 缺失字段不丢失
- [x] UpConfig 读取失败/为空时不会执行 up，更不会用空值覆盖线上配置
- [x] daemon 停止时 up_options 显示“读取失败”，执行按钮禁用
- [x] up_options 执行完能看到退出码、stderr 与登录链接
- [x] timeout 输入 `30` 被当作 30 秒，非法输入即时提示
- [x] “重置”不再是无提示的 30 秒超时失败（2026-12-26：`up --reset` 秒级返回 Running）
- [x] 统一页面「提交配置」绝不携带 --force-reauth，「强制重新认证」是独立操作且有二次确认
- [x] 修改已有节点配置时不丢字段、不触发重新认证、不新建节点
- [x] 二维码由 App 根据 AuthURL 自绘，本机浏览器路径可用（外部扫码路径与 API 17 待验）
- [x] 认证 URL 与二维码不出现在 app.log、日志导出和任何持久化存储中
- [ ] 认证取消、超时、URL 过期都有明确提示且可重新发起（**取消已验证**，超时/过期未测）
- [x] NeedsLogin 状态下不调用 whoami，身份展示来自 status --json
- [x] 页面不再出现 qr/json 参数开关，二维码区域仅保留 CLI 提示文案
- [x] 「重置」是与执行平行的独立醒目按钮且有二次确认，不会被误当普通提交
- [x] 配置 auth-key 时自动走非交互登录，失败展示原始错误并可切换交互认证
- [x] 未登录时点顶部开关跳转登录选项页，而不是 30 秒超时
- [x] （新）「清除部署」清空二进制、状态、UpConfig 与下载缓存，冷启动不再自动安装（2026-12-26）
- [x] （新）「安装 / 更新」「清除部署」执行期间两个按钮禁用、结束后恢复
- [x] （新）顶部连接开关执行期间禁用并显示“连接中…/断开中…”（2026-12-26）
- [ ] （新）安装失败（如下载中断）有重试与断点续传，且失败原因可读（2026-12-26 实测出现过“下载失败”）
- [ ] （新）图形二维码在 API 17 设备上可生成并被扫码识别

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

## 七、下一步计划（2026-12-26 规划）

按优先级排序，前三项都是“首次使用体验”的硬缺口，建议按顺序做。

### 第一步：首启部署体验（P0-1 剩余）

1. **安装状态机与进度**：`UpdateManager.installOrUpdate` 增加进度回调（下载字节/总字节、校验、替换），首页与网络页共用同一状态源；完成后自动刷新两处版本行，不再需要重进页面。
2. **root 授权引导**：首启单次探测 `su` 可用性，未授权时给出说明与“重试授权”按钮，而不是静默失败；PersistentSu 只 fork 一次，避免授权队列。
3. **安装失败可读 + 可重试**：今天实测出现过下载 37.8MB 后“下载失败”，需要区分 DNS/中断/校验失败，并提供重试；条件允许时做断点续传。

### 第二步：结构化收尾（R6 剩余）

4. **`version --json` 接入**：版本行、安装校验统一解析 `short`/`long`，删除文本切分；解析失败按“未知/版本差异”提示。
5. **whoami 接入（可选）**：Running 后再补充账号信息，NeedsLogin 状态仍只用 `status --json` 的 `Self`。

### 第三步：守护进程前置校验（P0-3 剩余）

6. **启动前置检查**：二进制存在/可执行、主路由表默认路由、DNS 可达；失败时给出“安装二进制 / 修复网关 / 检查网络”的可执行动作，替代当前只回显失败。
7. **错误归类**：把 `ENETUNREACH`、connection refused、超时映射成中文原因（本轮在 MuMu 上就是缺默认路由导致控制面不可达）。

### 第四步：认证边角回归（R1/R8 剩余）

8. `--force-reauth` 实测：已 Running 节点只更新认证、不新建节点、不丢配置。
9. `NeedsMachineAuth` 真机场景：提示“等待管理员批准”且停止重试（可用控制台设备审批开关构造）。
10. AuthURL 超时/过期：给出“链接已失效，重新发起”的路径，且重发时旧链接状态可见。
11. **API 17 图形二维码验证**：ARM API 17 真机/镜像上确认生成与扫码识别（当前 x86 API 17 无可用 tailscale 二进制、AOSP 4.2 `su` 受限）。

### 第五步：可选增强

12. auth-key 安全传输（P2-11）：一次性二维码 / 剪贴板 / 文件导入，密钥不落盘。
13. 回归清单全绿后清理第四节未验证项，并把 1.4 的实测记录并入正式文档。

## 八、默认路由多网卡适配实测（2027-01-02，vivo Y51t L / Android 5.1.1）

### 8.1 测试前提

- 包：2.1-beta4 / versionCode 19（`main` 表单默认路由版本）。
- 为了拿到“纯系统行为”基线，先在数据层关掉 app 的全部路由动作：`gateway_auto_enabled=false`、清除 `gateway_manual_ip` / `gateway_manual_locked` / `gateway_interface`、`auto_enable_wifi` 与 `auto_start_daemon` 均为 false，随后 `am force-stop`；用户在系统里禁用本应用自启动并重启手机。
- BT PAN 由用户手动连接（手机作为 NAP 客户端）。连接前、连接后各抓一次 `ip rule`（v4/v6）、`ip route show table all`（v4/v6）与接口地址。

### 8.2 连接前（重启后，无 WiFi / 无 BT PAN / 移动数据未起）

- 接口：只有 `lo` 与 `rmnet0`（UP 但无 IP），无 `wlan0` / `bt-pan` / `tailscale0`。
- `ip rule`（v4、v6 完全一致）：

```
0      from all lookup local
10000  fwmark 0xc0000/0xd0000 → 99
13000  fwmark 0x10063/0x1ffff → 97
15000  fwmark 0x0/0x10000     → 99
16000  fwmark 0x0/0x10000     → 98
17000  fwmark 0x0/0x10000     → 97
23000  fwmark 0x0/0xffff uidrange 0-0 → main      ← root 走 main
32000  unreachable
```

- 路由：**任何表都没有 default**；main 表为空；root 流量落到 32000 直接 unreachable。

### 8.3 连接后（BT PAN 已连）

- `bt-pan`：v4 `192.168.44.10/24`；v6 `240a:4298:200:3886:…/64`（SLAAC，dynamic）+ `fe80::72d9:23ff:fe86:db3d/64`。
- 新增 rule：`13000 fwmark 0x10064/0x1ffff → 1029`、`14000 oif bt-pan → 1029`、`19000 fwmark 0x64/0x1ffff → 1029`、`22000 fwmark 0x0/0xffff → 1029`。
- 新增 per-net 表 **table 1029**：

```
default via 192.168.44.1 dev bt-pan  table 1029  proto static
192.168.44.0/24 dev bt-pan            table 1029  proto static  scope link
default via fe80::2abe:43ff:fedd:f6bf dev bt-pan  table 1029  proto ra  metric 1024  expires 7182sec   (v6)
```

- **main 表仍然没有 default**，只有内核加的链路路由 `192.168.44.0/24 dev bt-pan proto kernel src 192.168.44.10 metric 229`；v6 同样没有。

### 8.4 结论（app 设计基线）

1. **网关必须从 per-net 表取**：实测 main 表在这台设备上永远是空的，网关只在 1029。原实现只读 `ip route show default`（= main），全新安装且缓存为空时会“找不到网关”直接跳过配置。
2. **表名不稳定**：同一个网络在重启前显示为 `table bt-pan`，重启后显示为 `table 1029`；main 表的行则**不带 `table` 字段**。所以解析只能按 `dev` 匹配，并用“有无 table 字段”区分 main 与 per-net 表。
3. **main 必须补 default**：root 走 `23000 uidrange 0-0 → main`，tailscaled 自己会加 `5210 fwmark 0x80000/0xff0000 → main`；不补就落到 32000 unreachable。这正是 1.3 第 11 条（首次运行 `defaultRoute=` 空、控制面 `network is unreachable`）的根因。
4. **v6 同样要补 main**：v6 默认路由只在 1029（`proto ra`，网关为链路本地地址），main 没有；`via fe80::… dev <iface>` 写入 main 合法。
5. **只写 main 不碰 1029/rule 是安全的**：普通 App 走 `22000 → 1029`，我们写 main 只影响 uid0 与打了 0x80000 标记的 tailscaled。
6. **netd 建表是异步的**：连接瞬间 1029 里可能还没有 default，配置前需要短轮询。
7. **v6 RA 默认路由带 `expires`**：复制到 main 后不会自动过期，必须每次网络事件重建。
8. 命令可用性：`ip -o -f inet addr show` 正常；`ip -o link show` 在本次出现过无输出卡死，解析统一只用 addr 命令。

### 8.5 已落地改动（2.1-beta5 / versionCode 20）

- 网关发现改为一次 `ip route show table all`，按 `dev` 解析 v4/v6 网关（优先非 main 表）：`defaultRoutes` / `gatewayOf` / `parseTableRoute`。
- IPv6 也做 main 表多网卡默认路由，metric 规则与 v4 相同（优先网卡 100，其余 101…）。
- 修清理逻辑 bug：“我们的条目”只按 metric 区间（100–199）判定，不再要求网卡仍在集合里 —— 所有网卡断开时也能清干净。
- 新增 per-net 默认路由短轮询（500ms × 最多 5s，仅 v4、且无手动锁定时）。
- 写入失败自动 `onlink` 重试（网关不在 main 同网段路由时的兜底）。
- 诊断日志新增「网关发现」「默认路由规划 v4/v6」两行。
- 单测：`parseTableRoute`（main 无 table 字段 / 表名为网卡名 / 数字 / v6 RA / unreachable）、`gatewayOf`（优先 per-net、无默认路由的网卡不串网关）。

### 8.6 真机验证结果（2027-01-02 22:44，2.1-beta5 / 19，BT PAN 已连）

- 触发方式：设置页点「获取网关」（`reconfigure(force = true)`）。
- 日志：

```
网关发现(1 网卡): bt-pan v4=192.168.44.1/v6=fe80::2abe:43ff:fedd:f6bf
默认路由规划 v4=[bt-pan via 192.168.44.1 m100] v6=[bt-pan via fe80::2abe:43ff:fedd:f6bf m100]，force=true
main 表 IPv4默认路由已更新：bt-pan(metric 100)
main 表 IPv6默认路由已更新：bt-pan(metric 100)
```

- main 表结果：`default via 192.168.44.1 dev bt-pan metric 100`、`default via fe80::2abe:43ff:fedd:f6bf dev bt-pan metric 100`；table 1029 与 `ip rule` **完全未被改动**。
- 清理：手工插入 `default via 192.168.44.1 dev bt-pan metric 105` 后再刷新，105 条目被识别为自有区间并删除，只剩 metric 100。
- 修复了「优先网卡」行标题被挤压竖排的问题（标题 `wrap_content`，取值 `0dp + weight` + 单行省略），2.1-beta6 / 21 已装机确认。

### 8.6.1 重要修正：root 流量并不走 main（2027-01-02 22:50 双网卡复测发现）

双网卡（wlan0 `192.168.137.103/24` + bt-pan `192.168.44.10/24`）实测时发现：

- main 表已写入 `default via 192.168.137.1 dev wlan0 metric 100` 与 `default via 192.168.44.1 dev bt-pan metric 101`，但 `ip route get 8.8.8.8`、甚至 `ip route get 192.168.137.1`（就在 wlan0 同网段）都返回 `via 192.168.44.1 dev bt-pan`。
- 原因在 rule 顺序：`22000 fwmark 0x0/0xffff → 1029` 排在 `23000 uidrange 0-0 → main` **之前**，未打标的 root 流量先命中 22000，落到 netd 的 per-net 表（本次是 bt-pan 的 1029），根本走不到 main。
- 因此 8.6 里“ping 通就说明 main 路由生效”的结论**不成立**：之前 ping 成功走的是 1029 表。
- main 表的真实消费者是 **tailscaled**：它在启动后自己添加 `5210 fwmark 0x80000/0xff0000 → main`、`5230 → default`、`5250 → unreachable`（见 8.2 重启前快照），带 0x80000 标记的流量才会查 main。要验证 main 路由，必须让 daemon 运行后再 `ip route get <ip> mark 0x80000`，或用 `ip rule` 确认 5210 存在。
- 另一个观察：系统活跃默认网络是 **100 = Bluetooth Tethering**（`dumpsys connectivity`：BT Score 29 > WiFi Score 20，WiFi `everValidated{false}`），与我们静态优先级（wlan > bt-pan）相反。也就是说 tailscaled 会走 wlan0，而系统 App 走 bt-pan；如果该 WiFi 没有外网，tailscaled 会断而系统正常 —— 建议优先跟随系统活跃网络，静态优先级只做兜底。

双网卡配置结果（静态优先级实现）：`wlan0 m100` + `bt-pan m101`，v6 只有 `bt-pan m100`（wlan0 无 RA 默认路由，日志有“wlan0 拿不到 IPv6网关，跳过”）；WiFi 关闭后内核淘汰 wlan0 条目，root 侧自动回落到 bt-pan（ping 仍通，但如上一节所述这次回落发生在 1029 表）。

### 8.6.2 改为“跟随系统活跃网络”后的验证（2027-01-02 22:54，2.1-beta7 / 22）

- 实现：`GatewayManager.systemActiveInterface()` 用 `ConnectivityManager.activeNetworkInfo` 的类型映射到网卡；优先顺序改为 **用户指定 > 系统活跃网络 > 静态优先级**，日志会打印 `优先网卡: bt-pan（系统活跃网络）`。
- 结果（WiFi + BT PAN 并存，系统活跃网络 = BT PAN）：`bt-pan via 192.168.44.1 m100`、`wlan0 via 192.168.137.1 m101`，与 netd 的选择一致。
- **main 路由生效证明**：daemon 启动后 `ip rule` 出现 `5210 fwmark 0x80000/0xff0000 → main`、`5230 → default`、`5250 unreachable`、`5270 → 52`；临时在 main 加 `198.51.100.1 dev lo` 后，
  - `ip route get 198.51.100.1 mark 0x80000` → `198.51.100.1 dev lo`（**命中 main**）
  - `ip route get 198.51.100.1`（无标记）→ `via 192.168.44.1 dev bt-pan`（走 1029）
  - 删除临时路由后，标记流量回落为 `via 192.168.44.1 dev bt-pan`（即 main 里的 metric 100 条目）
  这同时确认了：**tailscaled 的出网确实由我们写入 main 的默认路由决定**，而普通/root 未打标流量不受影响。

### 8.6.3 IPv6 生效验证（2027-01-02 23:40，2.1-beta7 / 22）

背景：tailscaled 在双栈可用时会优先用 IPv6 连控制面/DERP，若 main 表没有 v6 默认路由就会连不上控制面。

- 基线：main 表只有我们写入的 `default via fe80::2abe:43ff:fedd:f6bf dev bt-pan metric 100`（v6 链路本地网关），netd 的 per-net 表里也有同一条 `proto ra` 默认路由。
- tailscaled 确实在用 v6：`netstat -tn` 有 4 条 `tcp6 … ESTABLISHED`，源地址是 bt-pan 的全球地址 `240a:4298:200:3886:…`，目的均为 `:443`（控制面/DERP）。
- **A/B 验证**：删除 main 里的 v6 默认路由后，已建立的 v6 连接不中断但出现 `Send-Q 3079/715/265` 堆积（数据发不出去）；恢复该路由 20s 后 Send-Q 全部归零、传输恢复，`ping6 2400:3200::1` 正常。
  → 证明 tailscaled 的 v6 出网确实依赖我们写入 main 的这条默认路由。
- 源地址选择正常：内核自动选用 bt-pan 的全球 v6 地址作为源，无需额外配置。
- 已知缺口（✅ 已在 2.1-beta8 / 23 修复）：
  1. **纯 v6 网卡会被忽略** → 已修：`allInterfaces()` 额外读 `ip -o -f inet6 addr show`，把“有全球 v6 地址但没有 v4”的网卡以 `ipv4=""` 补进列表（解析用 `parseAddr6Interface`，排除 fe80/lo/tailscale）；`planDefaults` 的 v4 分支跳过这类网卡、v6 分支正常为它写 main 默认路由；设置页网卡行显示「仅 IPv6」；BootService 的联网等待遇到纯 v6 网卡不再死等 ICMPv4。
  2. **RA 过期后残留** → 已修：v6 网关不再走 `lastGateway` 缓存兜底，只认当前 per-net 表里的实时通告；一旦通告消失，本轮规划就不包含该网卡，`reconcile` 会把 main 里对应的旧条目删掉（日志 `main 表 IPv6默认路由已更新`）。仍有前提：需要一次网络事件或手动刷新来触发重算。
- 单测补充 `parseAddr6Interface`（全球 v6 / fe80 链路本地 / ::1 / v4 行误判）。

### 8.8 IPv4/IPv6 转发开关的持久化（2027-01-03）

- 原实现只执行 `sysctl -w net.ipv4.ip_forward=…`，重启后内核参数回到默认值，开关状态丢失（UI 也只是回读 sysctl，不可信）。
- Android 上没有 `sysctl.conf` 的生效机制、`persist.*` 属性也管不到内核参数，所以“用系统能力”最靠谱的落点就是**我们的开机自启服务**：把用户选择写进 SharedPreferences（`forward_ipv4_enabled` / `forward_ipv6_enabled`），在 BootService 的「阶段 2.5」按保存值重新 `sysctl -w` 一次（放在起 daemon 之前，保证 tailscaled 需要转发时已经就绪）。
- 只有用户显式操作过（prefs 里存在对应键）才写入，避免覆盖系统默认策略。
- 真机验证（21c6d937）：点开关 → prefs 落盘 `forward_ipv4_enabled=true`；手工 `sysctl -w net.ipv4.ip_forward=0` 后启动 BootService（模拟开机），日志出现 `恢复 IPv4 转发：开启`，`sysctl -n net.ipv4.ip_forward` 回到 1。

### 8.7 仍待验证 / 待决策

- **main 路由真实生效验证**：需要 daemon 运行（rule 5210 存在）后执行 `ip route get 223.5.5.5 mark 0x80000`，应命中选定网卡；否则用 `tailscale status` 是否 online 反证。
- **优先网卡策略**：已按“跟随系统活跃网络，静态优先级兜底”实现并验证（见 8.6.2）。
- ~~断链 fallback 完整验证~~（✅ 2027-01-02 23:25 已验证）：手动关闭 WiFi 后 `wlan0` 消失、`ip rule` 里的 wlan0 规则随之移除，main 表只剩 `bt-pan via 192.168.44.1 metric 100`（v4）与 v6 `bt-pan metric 100`，`ip route get 223.5.5.5 mark 0x80000` 仍走 bt-pan m100；app 收到断开广播后跑了一次 reconfigure（`1 网卡`、`force=false`、结论“已符合期望，无需改动”），说明 wlan0 的 m101 条目没有残留。注意本轮主用网卡就是 bt-pan，所以不涉及跨网卡切换，只验证了“消失的网卡被清理 + 标记流量不受影响”。
- v6 的 RA 路由带 `expires`，复制到 main 后不会自动过期：换网/断链后需依赖下一次网络事件重建，长时间静置场景待观察。
- ~~总开关关闭状态下 WiFi 广播路径是否真的跳过~~（✅ 2027-01-02 23:33 已验证）：关掉总开关（日志 `自动配置默认路由 关闭`）后打开 WiFi 并连上热点，日志只出现 `自动配置默认路由已关闭，跳过 WLAN 连接后的路由配置` 与 `…跳过 WLAN 断开后的路由清理`，没有任何 `网关发现` / `默认路由规划` 输出；main 表保持原样（仍只有 `bt-pan m100`，wlan0 只多了内核链路路由，未新增 m101 默认路由）。测试后已把开关恢复为开启并触发一次刷新，main 恢复为 `bt-pan m100` + `wlan0 m101`。
  附带观察：断开方向的跳过日志在一次断开中重复出现 7 次（系统状态机重复回调），目前只是日志噪音，如需可加去重节流。
- 测试方法备忘：这台 vivo ROM 上 `svc wifi disable` 不生效（`settings get global wifi_on` 仍为 1、WLAN 保持 CONNECTED），要断网必须手动关 WiFi 快捷开关。
