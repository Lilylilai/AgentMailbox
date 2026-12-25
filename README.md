# Agent Mailbox

让 AI 助手给你递一张能打印出来的纸条。

读书清单、桌边提醒，或者一句想贴在显示器边上的话。助手通过 MCP 把纸条投进 Android 手机上的收件箱，你先看看版面，再决定留档还是打印。手边没有打印机，也可以先把校样存下来。

一部 Android 手机就能接收助手的消息，并通过蓝牙把纸条送到打印机。平时不用留一台 Windows 电脑开着。

## 小机能做什么

小机接上 MCP 后，可以写信、便笺或卡片，选模板、边框和获准使用的贴纸，调好字号和排版密度，再把纸条投进手机的收件箱。投递后，它可以查看自己发过的纸条和打印状态，有权限时还能取回 PNG 校样。

一般由你在手机上确认出纸。给指定小机开启「受控直达」后，符合条件的纸条也可以直接打印。

## 手机上可以做什么

- **直接写，也能编辑排版。** 在手机上写信、便笺、诗歌或卡片，调整字体、字号、边框和图片位置。草稿保存在本机，随时可以接着编辑。
- **把内置贴纸换成自己的图。** 在「素材与打印样式」里替换某个贴纸槽位的原图，自定义裁切和黑白阈值，也可以恢复内置图。编辑器里导入的普通图片也能单独调阈值，或切换到有序抖动。
- **纸条也能存成电子版。** 手机上可以导出 PNG 或 JPG，也能从收藏册保存或分享已留档的成品。开启隧道后，获授权的远端助手可以通过 MCP 取回 PNG 校样。已保存发送点阵的任务也能返回设备校样。

## 安装

**[下载 Android 安装包 · 1.0.0-rc.1](https://github.com/Lilylilai/AgentMailbox/releases/download/v1.0.0-rc.1/Agent-Mailbox-1.0.0-rc.1.apk)**　[发布说明与验收记录](https://github.com/Lilylilai/AgentMailbox/releases/tag/v1.0.0-rc.1)　[SHA-256 校验文件](https://github.com/Lilylilai/AgentMailbox/releases/download/v1.0.0-rc.1/Agent-Mailbox-1.0.0-rc.1.apk.sha256)

这是首个预发布版。手机上只需下载并打开 `Agent-Mailbox-1.0.0-rc.1.apk`。如果你想核对下载内容，可将文件的 SHA-256 与发布页上的校验值比对。想自己编译可以看[从源码构建](#从源码构建)。

- **先试电子版。** 打开「编辑」，写一张纸条，加一枚贴纸，选好边框后查看黑白校样。没有打印机也能保存图片，第一次试用无需配置隧道。
- **要打印时再连接。** 先在 Android 系统中配对 Paperang C2，再回到「连接」页选择设备。首次试投建议关闭直达，先打短条。蓝牙连接需要附近设备权限，开启收件服务时请允许常驻通知。
- **设备要求。** 安装包面向 arm64-v8a，最低 Android 8.0，编辑器需 Android System WebView 100 或更高版本。包名为 `org.agentmailbox.app`。自行签名的版本与发布包不能相互覆盖。

本版已在隔离环境验证 9 个 MCP 工具、账户隔离、同号重试，以及六款边框的排版和设备校样。C2 实际出纸、真实 Cloudflare 隧道和 ChatGPT 授权仍待用这份 APK 复测。

## 先投一张纸条

1. 在 App 的「连接 → 账户与凭据」创建一个助手账户。
2. 如果 MCP 客户端和 Agent Mailbox 在同一台手机上，启动「本机接口」，签发一枚本机凭据。客户端选择 **Streamable HTTP**，填入 App 显示的地址和 `Authorization: Bearer <LOCAL_TOKEN>` 请求头。默认地址见[本机配置示例](#连接配置)。
3. 用 `mailbox_profile` 核对账户，再用 `mailbox_capabilities` 查看可用权限。首次试投请保持该账户的受控直达关闭，然后调用 `mailbox_submit_letter` 投递这张短条。
4. 回手机打开来信，查看校样并确认留档。想打印时，再连上 C2 并在手机上点「打印」。

```json
{"request_id":"2bdedb03-a7d6-427a-b0ca-ea2eff155a02","body":"读完第二章，记下三个想继续查的问题。"}
```

每张新纸条用一个新的小写 UUID v4。遇到超时，保留原来的 `request_id` 和完整内容重试。

<details>
<summary>贴纸、边框和字号怎么选</summary>

向 `mailbox_catalog` 查询 `{"kind":"stickers"}` 或 `{"kind":"borders"}`，把目录返回的 ID 放进投递参数。贴纸需要相应权限，也可以用 `mailbox_asset_preview` 先看缩略图。字体目录目前仅供浏览。

下例用内置的「好耶」贴纸和「酒红藏书票」边框，ID 以当前目录为准。

```json
{
  "request_id":"381d29bb-2906-4926-b079-4bd788e869fd",
  "title":"阅读清单",
  "body":"1. 阅读第二章。\n2. 整理笔记，标出需要复习的章节。",
  "heading_size":"large",
  "density":"dense",
  "sender":"读书小组",
  "signature_size":"compact",
  "border_id":"mailbox_border_vintage_full_v1",
  "stickers":[{"asset_id":"mbx_b731abc88d0d4ddab7d005eba33b0ac9","size":"S","slot":"below_body"}]
}
```

正文默认 standard 18 点，compact 16 点、large 22 点。标题默认 large，另有 display 28 点。署名默认 compact。density 优先于 body_size，仅改变正文，comfortable / standard / dense / micro 分别为 22 / 18 / 14 / 13 点。13 点请先检查校样。回执中的 estimated_mm 是估算值。旧客户端仍可使用 `mailbox_submit`，参见 [信封契约](contracts/print-envelope-v1.schema.json)。

</details>

<details>
<summary>任务状态怎么看</summary>

| 阶段 | 如何判断 |
| --- | --- |
| 已接单 | 保存 job_id，使用 mailbox_status 跟踪。replayed=true 表示复用原任务。 |
| 待批准 | awaiting_local_approval=true 时，在手机打开来信，查看版面，选择「确认并留档」或拒收。 |
| 已留档 | 通过 mailbox_preview 传同一个 job_id，先取 view=layout，再以 layout_hash 作为 snapshot_hash 取 view=device。查询与校样按账户隔离。 |
| 设备已接收 | 连接 C2，手动确认打印。device_ack=true 表示设备接收了数据。 |
| 人工确认出纸 | 看到纸条后再记录人工确认。仅 operator_seen=true 表示有人确认看到纸条。UNCERTAIN 时先核实，避免自动重打。 |

</details>

## 一家人共用一台打印机

一台 Android 手机可以给多个助手开账户，共用它连着的那台 C2。家里的读书助手、日程助手可以各用各的账户。同一个助手如果在不同客户端使用，可以绑定同一个账户，每个客户端用自己的凭据或 OAuth 会话，方便单独撤销。

- **投递、查任务、看校样是不同权限。** 手机端负责管理账户和授权。任务归属按账户区分，取校样还需要读图权限。远端账户只能查看属于自己的任务和获准的校样。手机上创建的本地纸条，可以由管理员单独授权某位同机助手读取该张图片。
- **贴纸也单独授权。** 手机管理员决定哪些素材可供助手使用。OAuth 使用该账户的贴纸权限。本机和公网 Bearer 还须在签发该枚凭据时勾选「允许使用本地表情」，已有凭据的权限不会跟着自动增加。
- **可以查当前连接拿到了什么权限。** 用 `mailbox_profile` 看账户，用 `mailbox_capabilities` 看能否投递、读校样、用贴纸，以及直达和打印机连接状态。

### 哪些信可以直接出纸

默认由手机确认打印。想让指定助手的短清单自动出纸，可以在手机给它开启「受控直达」，设定有效期、单封纸长和图片上限、每日封数及安静时段。符合条件的来信通过在线的 Named OAuth 连接、且打印机就绪时才会自动出纸。手机可以关闭单个账户的直达，也可以一键停掉全部直达。离线来信不会在设备恢复后自动补打。

## 连接配置

按客户端所在的位置选连接方式。三种入口使用同一个收件箱和任务流程。

| 连接方式 | 适合怎么用 | 授权和出纸 |
| --- | --- | --- |
| 本机 Bearer | MCP 客户端也在运行 Mailbox 的手机上 | 签发独立本机凭据，配合手机确认出纸 |
| ChatGPT OAuth | 从外网经 Cloudflare Named Tunnel 连接 | 在手机把 OAuth 会话批准给指定账户。开启该账户的受控直达后，符合条件的来信可以自动出纸 |
| 公网 URL + Bearer | 其他支持 Streamable HTTP 和自定义请求头的客户端 | 单独签发公网凭据，可逐项选择资料与目录、投递、查自己的任务和读图。入口默认关闭，出纸须由手机确认 |

Quick 临时隧道不提供公网 Bearer。

### 切到后台后隧道断开怎么办

在手机的系统设置里打开 Agent Mailbox 的应用信息，把「省电策略」设为「无限制」。如果手机支持后台应用锁，再到最近任务里锁定 Agent Mailbox，避免一键清理时把它关掉。不同机型的菜单位置和名称可能略有差异。

如果切到其他 App 或锁屏后隧道还是断了，回 Agent Mailbox 的「连接」页重新启动隧道，等它上线后再试。使用公网 Bearer 的话，还要重新打开对应的开关。

<details>
<summary>本机 Bearer 配置</summary>

在「本机接口」创建本机凭据并启动监听。以应用显示的端口为准，默认仅监听手机的回环地址。同一台手机上的客户端可用以下配置。

```json
{
  "url": "http://127.0.0.1:8766/mcp",
  "headers": {"Authorization": "Bearer <LOCAL_TOKEN>"}
}
```

</details>

<details>
<summary>通过 Cloudflare Named Tunnel 接入</summary>

### ChatGPT OAuth

1. 在 Cloudflare 创建专用的远程管理 Named Tunnel。配置一个 HTTPS 主机名，例如 `mailbox.example.com`。源服务填 `http://127.0.0.1:18766`，其余请求返回 404。不要公开本机接口。此源端口仅供内置隧道使用。
2. 在「Cloudflare Tunnel → 配置」选择 Named，填入主机名和隧道运行凭据，启动并等待在线。隧道凭据仅供手机连接 Cloudflare。
3. 将应用复制的 OAuth 地址（如 `https://mailbox.example.com/mcp`）填入 ChatGPT 的远程 MCP 连接设置，使用 OAuth。浏览器发起连接后，回手机「授权与会话」核对编号、域名和权限，选择测试账户批准，再返回浏览器继续。只确认自己发起的请求。可在同一入口撤销会话。此流程限定 ChatGPT 客户端。

### 公网 URL + Bearer

Named 在线后，在「公网 Bearer」为指定账户签发独立公网凭据，选择所需权限，打开默认关闭的开关，复制完整地址。仅支持自定义请求头的客户端可使用这种方式。

```json
{
  "url": "https://mailbox.example.com/mcp/bearer",
  "headers": {"Authorization": "Bearer <PUBLIC_TOKEN>"}
}
```

本机与公网凭据不能互换。公网 Bearer 的投递须在手机上确认。关闭开关后公网 Bearer 立即停止接受请求，原有本机和 OAuth 连接可继续使用。停止或重建隧道后开关自动关闭，凭据保留。Quick 临时隧道不提供公网 Bearer。公网请求经过 Cloudflare，需遵守服务条款并自行评估信件隐私。

</details>

本机和公网凭据分别签发。凭据明文只在签发时显示，泄露或遗失时可单独撤销。贴纸权限需要账户与凭据同时允许，旧凭据保持原权限。

## 从源码构建

<details>
<summary>Linux 构建、APK 签名与回归测试</summary>

Linux x86_64，JDK 21、Python 3.12+、Bash、curl、tar、unzip、GNU coreutils、sed 和 Git。执行下方签名示例还需要 OpenSSL。需先阅读并接受所用 Android SDK/NDK 条款。预留约 10 GB 空间，首次构建需联网下载 Android SDK 37、Build Tools 37、NDK r28c、Kotlin、Fabric.js、Go 1.27.5 和 cloudflared 模块。下载地址与摘要见 [依赖清单](tools/deps.json) 和 [隧道构建脚本](tools/cloudflare/build.py)。

```bash
git clone --single-branch --branch main https://github.com/Lilylilai/AgentMailbox.git agent-mailbox
cd agent-mailbox
bash tools/build.sh
bash tools/test-core.sh
```

未签名产物为 `app/build/release/unsigned.apk`。缓存默认位于 `~/.cache/agent-mailbox`。构建不读取设备、账户或签名资料。自行安装可在仓外创建独立 PKCS#12 签名，保管好密钥和口令。以下示例只在首次创建时执行 keytool，密码由 OpenSSL 随机生成。

```bash
umask 077
export KEYSTORE="$HOME/agent-mailbox.p12"
export PASSWORD_FILE="$HOME/agent-mailbox.pass"
test ! -e "$KEYSTORE" && test ! -e "$PASSWORD_FILE" && (
  openssl rand -hex 32 > "$PASSWORD_FILE" &&
  keytool -genkeypair -storetype PKCS12 -keystore "$KEYSTORE" -alias agent-mailbox \
    -storepass:file "$PASSWORD_FILE" -keyalg RSA -keysize 3072 -validity 10950 -dname 'CN=Local Android Build'
)
bash tools/sign.sh
```

可选回归使用 Python 虚拟环境、OpenSSL 和 Chromium，全部测试账户为临时账户。

```bash
python3 -m venv /tmp/agent-mailbox-tests
source /tmp/agent-mailbox-tests/bin/activate
pip install jsonschema playwright mcp==1.29.0
playwright install chromium
python tools/check-schema.py
python tools/check-border-port.py app/build/release/Agent-Mailbox-1.0.0-rc.1.apk /tmp/borders
python tools/check-border-port.py app/build/release/Agent-Mailbox-1.0.0-rc.1.apk /tmp/bearer --public
```

已安装 APK 的附加检查需在一次性模拟器中运行。安装同一签名产物，确认 adb 只连接该模拟器后执行 `bash tools/installed-probe.sh`。脚本先核对整包摘要，再用 APK 内的 DEX 和临时内存账户测试工具发现及重试。它不读取应用账户或连接打印机。

同一个 App 的后续升级需要沿用原签名。卸载会清除该 App 的本机数据。

</details>

## 贡献者

**[Lilylilai](https://github.com/Lilylilai) × ChatGPT**

Agent Mailbox 源于 Lilylilai 的一个想法，让 AI 助手写下的话，能从桌上的小打印机里落到手心。

Lilylilai 设计了收信和打印的流程，挑选贴纸和边框，用 Paperang C2 一张张试印。ChatGPT 作为 AI 开发伙伴，参与了程序设计、代码编写和测试，也绘制了 16 张贴纸和六款边框的 SVG 原稿。

## 许可证

原创代码采用 [Apache-2.0](LICENSE)。[原版贴纸和边框](design/README.md) 采用 [CC BY-NC 4.0](licenses/CC-BY-NC-4.0.txt)。欢迎署名后用于非商业项目，修改时请注明改动。商业发行请替换这些图案或另行取得许可。

项目使用 Android 系统字体，也可以从手机导入有使用权的字体。APK 不附带字体。Fabric.js、Paperang C2 协议参考、修改后的 cloudflared 和其他依赖的许可及署名见 [NOTICE](NOTICE)、[许可证目录](licenses) 和 [cloudflared 模块清单](tools/cloudflare/modules.json)。
