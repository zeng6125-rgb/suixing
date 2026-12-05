# JAgent

手机端的 AI Agent。给它一个 OpenAI 兼容的模型接口，它就能读你的屏幕、点你的手机、改你的文件、跑你的命令、按时提醒你。

> 项目曾名「灵枢 / Lingshu」「JAgent / Suixing」，现统一为 **JAgent**；包名仍是 `com.suixing.agent`（历史沿用，不代表产品名）。从旧包名升级意味着一次全新安装：会话记录与设置不会迁移。

> **会话存储**：`chats/store/<id>.meta`（元数据 + 累计统计）+ `<id>.<gen>.jsonl`（每行一条消息的追加日志）。保存一轮只追加尾部，不再全量重写——32 MB 的会话每轮保存从「序列化 + 写 32 MB + rename」降到「追加几十字节到几 KB」。重排类操作（编辑重答、分支切换）会换代重写，旧代留一代作回退。**装回 0.8.316 及更早版本看不到这些会话**；更早的 `<id>.json` 单文件格式已不再支持读取（迁移代码随兼容层一起删了），磁盘上残留的这类文件不会出现在列表里。

- Kotlin + Jetpack Compose（Material 3，Compose BOM 2026.12.00 / Kotlin 2.5.0 / AGP 9.5.3 / Gradle 9.8.2），通过 NDK/JNI 接入 Rust 文件搜索/编辑/变更观测、路径校验与命令解析、MCP 协议解析、用量只读投影与聚合、SSE 与接口载荷解析、共享 JSON 解码/编码、上下文预算与压缩规划、记忆提示词、Skill 目录与 URL 规则、领域安全/日期规则、列表顺序、性能统计、Markdown 解析、运行账本、工具入参脱敏预览、插件模板引擎、语音文本清洗、UI 树/网页正文提取、统一 SHA-256 及 PTY 内核；随包组件与固定来源见[第三方声明](THIRD_PARTY_NOTICES.md)。
- 目标平台：Android 8.0 (API 26) 及以上，`compileSdk` 为 37.2，`targetSdk` 为 37。
- 图片走 Coil 3（内存 + 磁盘双缓存、自动降采样），不再手写 `BitmapFactory` 与 LRU
- 不做云同步、不做遥测，API Key 只存在本机应用私有目录
- 支持 MCP：任何 MCP 服务器提供的工具都会并进模型可调用的工具表
- 支持技能（Skill）：把写好的操作手册放进手机，模型需要时自己读
- 支持插件（Plugin）：安装一个 zip 就能带来新工具、新的上下文注入与新的执行闸门
- 目标与斜杠指令：输入 `/goal 一句话目标`，助手会在当前会话持续推进并记录进度，直到确认完成、遇到卡点或被停止。`/goal` 查看，`/goal resume` 继续，`/goal clear` 清除。输入 `/` 可找其他工具，直接调用仍受审批档与助手禁用表约束。
- 当前源码版本 **0.9.15**（`versionCode` 743）。[本版更新记录](docs/releases/0.9.15.md)

## 界面与设计

视觉取舍参考了 [Aether 扶摇](https://github.com/Zhou-Shilin/Aether)——不跟随 Material 动态取色、层级靠表面阶梯而不是阴影、卡片走大圆角、整页 edge-to-edge；布局与交互为本项目自研。底层色板仍是一套手调的墨绿（深色侧底色 `#0F1412`、主色 `#8FD6B6`、正文 `#E8EFEA`，浅色侧白底 + 主色 `#1F6B4C`），作为「跟随壁纸」动态取色的基底；它已不再是独立配色选项。几个刻意的选择：

- **主题、配色与字体**：**主题**在「默认（Material 3）」与正式第三方组件主题「**MIUIX**」（`top.yukonga.miuix.kmp` 0.9.5-rc03，包含 `miuix-ui` / `miuix-preference` / `miuix-icons-symbol` 及全套 HyperOS 风格自补矢量，启用超椭圆卡片、官方与统一 `[2..22]`/`1.65dp` 风格图标库、原生顶栏/开关/滑杆/弹窗/底部表单，并在聊天长列表通过纯纵向过卷封装与帧同步状态融合 Miuix 弹性过卷与文字锚定）之间切换；**深浅模式**单独控制跟随系统 / 浅色 / 深色；**配色**对默认与 MIUIX 主题均同步提供「JAgent 配色」（Claude 暖纸色与陶土橙，默认）、「MIUIX 默认」（HyperOS 官方浅白/纯黑与 `#3482FF` / `#277AF7` 主题蓝）与 Android 12+「跟随壁纸」动态取色；**字体**提供「系统字体」与「JAgent 字体」（Serif 衬线体，默认）两项预设并同步作用于两种主题。墨绿与 Codex 已降级移除，老设置里存着它们会自动落到 JAgent 配色。
- **表面层级**。常驻界面用表面色阶和 1 dp 描边区分层次。抽屉展开时，聊天页投下 76 dp 严格外凸双指数衰减阴影（API 33+ 单 Pass AGSL 空间抖动），并按开合进度分条裁切跳过被遮挡像素、以零分配手势循环响应 120Hz 高刷交互。
- **MIUIX 玻璃效果**。在「设置 → 外观」选择 MIUIX 后可启用，默认关闭，需 Android 13 或更新版本。设置页使用官方玻璃顶栏，滚动列表为顶栏按钮提供背景采样。菜单、对话框和底部弹层采样并模糊页面背景，聊天页按钮与输入区使用纯色主题底板。
- **卡片 20dp 圆角、左侧抽屉导航**。没有底部导航条，会话页的纵向空间全部留给消息；顶栏左上角的按钮拉出抽屉（会话列表 + 助手 / 定时任务 / 文件 / 悬浮窗控制台 / 设置）。
- **edge-to-edge**。状态栏与导航栏透明，内容自己处理 insets；顶栏自带 `statusBarsPadding()`。列表页的底部让位走 **`contentPadding`**——内容画到手势条下面、滚到底时末行才避让，而不是给列表挂 `navigationBarsPadding()`（后者会让内容停在手势条上方，底下留一条空背景带）。`navigationBarsPadding()` 只留给 `SnackbarHost` 这类不该穿底的浮层。
- 会话页空状态是一个品牌标记加四条建议提示词（「看看现在屏幕上是什么」等），点一下直接填进输入框。
- 输入框那一行常驻一枚**模型胶囊**（当前模型名 + 思考强度徽标），点开是一张两页的卡：第一页是当前模型与思考强度滑杆，第二页是按端点、再按上游厂商分组的模型列表；各服务商搭配 `ProviderBrand` 官方 `lobe-icons` 矢量品牌徽标与自定义端点首字母标识，分组展开/收起附带 `animateItem` 列表过渡，全站核心交互容器与弹层统一接入 `preferredFrameRate(FrameRateCategory.High)` 与 `DefaultListCacheWindow` 列表预取。
- **折叠块展开/收起时钉住块顶边**。思考过程、工具条展开时，用同一套逐帧补偿把块顶边按在原位，内容往下长而不是把上面的东西顶走。
- 切会话时，转录与导航条在阅读位置恢复后一起 **180ms 原地淡入**，不缩放、不上下平移。入场图层常驻，避免切换时重建列表修饰符链；动画结束后透明度恢复为 1。
- 外观页可调主题、深浅模式（跟随系统 / 浅色 / 深色）、配色、字体（系统字体 / JAgent 字体）、字号、圆角、气泡宽度、打字机效果、边缘光、提示条停留时间。

## 功能

### 对话

- **多会话**：左侧抽屉顶部是会话列表，支持改名、置顶、归档、导出、删除；默认只渲染最近 12 轮，顶部可以「加载更早的 12 轮」。
- **流式输出**：正文、思考、工具调用分三路流式回来，思考段与工具段会把正文段切开，合并回一条回复里。
- **Markdown 渲染**（自研方言，Kotlin / Compose 渲染与 Rust 历史冷解析）：标题、有序 / 无序列表（支持嵌套）、表格、引用、代码块（含语言标签与复制按钮）、分割线、行内的加粗 / 斜体 / 删除线 / 行内代码、可点链接与自动识别的裸链接、文件路径可点。流式尾部仍使用增量解析与缓存。
- **助手正文图片**：Markdown 图片支持 HTTP(S) 直链和内联 Base64。点开后可双指缩放、拖动，点一下或返回关闭。
- **前台服务保活**：`AgentForegroundService` 在任务运行期间挂一条常驻通知（通知渠道「任务执行」），切后台不中断。
- **对话完成通知**：离开对话后，回复完成会通过独立的「对话完成」通知渠道提醒；点通知回到对应会话。
- **思考过程折叠块**：推理模型（DeepSeek-R1 系、国产网关的 `reasoning_content`）的思考实时流出来，包在「思考过程」折叠条里。
  - 正在流的那一块**总是展开**（看着它长出来正是用推理模型的意义）；结束后按「设置 → 对话配置 → 历史思考块展开」决定，默认收起。
  - 点标题逐块展开/收起，选择按会话记住。
  - 整段思维链**逐行**渲染在一张倒序虚拟列表里（几千行也不会把主列表拖慢），高度上限默认 180dp，可在「设置 → 对话配置 → 思考块高度」调成 240 / 320。
  - 流式时自动追尾，手指往上拖就停跟，真滚到底再跟回来（「思考块跟随最新」可关）。
- **工具条**：一轮里跑的**所有工具合成一张卡**，头部写「调用 N 个工具」与失败数，每行一个工具，每个工具**各自**点开看详情。
  - 详情里有入参（等宽字体、不截断）、一条分割线、「输出」标签与复制按钮、输出逐行进虚拟列表，以及工具返回的截图。
  - 工具条本身是普通 `Column`（不做虚拟列表、不设高度上限，所以不会被截断），只有单个工具的详情保留 180dp 上限。
- **每条回复下方有 token 统计**：入 / 出 / 思考 / 缓存命中 / 耗时 / 输出速度（tok/s），接口没返回 usage 时这一行不显示；「用时详情」「用量详情」可展开成卡片。
- **上下文圆环**：输入框那一行显示当前对话占上下文窗口的比例，快满时变红。分子只认**实测**口径（网关回报的 `prompt_tokens`，含按会话保持的最近一次；其次读落盘的 `meta.totals.contextTokens`），只有整个会话从没被报过用量时才用字符数 ÷4 估算兜底并标「约」。分母按**模型**取（`/models` 报过的自动填，没报过的落到 256k 默认）——换模型会换分母，所以同一个会话在不同模型下的百分比不同是正常的。
- **发送图片**（多模态模型可直接看图；用纯文本模型时请保持设置里「模型支持图片输入」关闭，否则带图请求会被接口拒绝）；附件也可以是文件。
- **语音输入**：默认关闭。打开后输入框旁出现麦克风，走JAgent自己的录音链路（AudioRecord → WAV → 你配置的 OpenAI 兼容 `/audio/transcriptions`），**不弹系统识别面板**；失败时可手动降级到系统识别。
- **语音输出**：「朗读回复」打开后，每条回复结束用系统 TTS 读出；模型也能自己调 `speak` 工具主动说话。
- **消息可改**：长按任意一条（或点它下面的「修改」）就地编辑。用户消息可以「只保存」也可以「重新发送」——重新发送会丢掉这条之后的所有内容并让模型重新回答；助手回复只能改文字。
- **消息分叉**：对最后一个问题点「重新回答」，新答案作为**另一个候选**追加在同一个问题上，不覆盖旧的；气泡下方的 `‹ 1/2 ›` 式切换器在候选之间来回切，切换只改显示，后面的对话都留着。
- **停止 / 插话**：运行中发送键变「停止」，点停即停（不等当前工具跑完）；输入框里有内容时它变成「插话发送」，在下一个模型边界把这句话插进同一轮。插话可以排队（插话方式：排队 / 立即）。
- **任务清单**：模型调 `todo_write` 时，输入框上方出现一条待办行（`已完成/总数`），点它可以展开完整清单；完成的条目从行上消失，跑完或停止整条收起。
- **自动跟随**：在底部时新回复自动滚到底，上滑看历史就暂停跟随，出现「回到最新」按钮。
- **右侧轮次导航条**：常驻 5 格，越往回读逐级解锁到最多 12 格；长按画出全部已加载轮次。点一格跳到那一轮，往上拉可以解锁更早的轮次。

**交互式终端**

主页菜单可打开终端，最多保留 4 个运行会话；退出页面后会话继续运行，通知可返回或停止全部。Android 会话优先使用随包 bash，失败依次回落 BusyBox sh、系统 sh，并显示实际选择。视口支持 ANSI/VT、颜色、光标定位、清屏、历史滚动和长按选字，也有粘贴、Ctrl/Alt 键条和中断入口。可视历史有保留上限；日志默认关闭，手动打开后按会话轮换保存，支持清除。应用进程被系统结束后，仅恢复“已中断”的记录，不恢复旧进程。

独立 `bash` 工具使用随包的 Android/Bionic GNU Bash，按能力设置选择 Root、Shizuku 或应用权限；不会越过设置的权限上限，也不会退回系统 sh。命令失败时返回实际输出和退出码。Bash 与动态依赖支持四个 ABI，无需另装 Termux。

Agent 的 `terminal_open/list/read/write/interrupt/close` 复用会话工具审批。Agent 自建终端只归所属聊天使用；用户手动开的终端需要授权当前任务，人工输入或点击“接管”会撤销授权。终端使用 Android 应用身份，可访问本应用私有文件。

### 虚拟屏

v0.9 已交付独立虚拟屏。让助手调用 `ui_virtual_screen`：`open` 开启屏幕，`open_app` 打开目标应用，`screenshot` 取帧，`preview` 显示或收起预览，`close` 关闭屏幕。虚拟屏开启期间，`ui_*` 和 `open_app` 自动指向它；关闭后恢复主屏操作。

预览浮窗支持手动触摸接管；收起预览时屏内应用继续运行。第三方应用在虚拟屏上启动需要 root，触摸操作需要无障碍权限；虚拟屏取帧直接使用 ImageReader。

ARM64 设备可在终端页按需安装实验性的 Alpine 3.22.2 或 Debian 12 环境。下载固定镜像并核对 SHA-256，安装后在本机检查 shell 和包管理器，成功才开放使用；不兼容的 ROM 会明确报错。`/workspace` 映射到应用工作区，Python / Node / Git 通过用户点击后运行发行版包管理器安装。PRoot 的 root 是模拟身份，仍受 Android 应用权限限制；系统、ROM 和后台兼容性需要设备实际验证。

**助手（人设）**

抽屉里的「助手」一行打开半屏助手面板（设置 → 数据 → 助手设置 是同一份内容的整页）。每个助手有自己的名字、头像、一句话说明、系统提示词、模型、可选的单独温度，以及一份工具开关。

所有字段都是**加法**：留空的项跟随当前设置，所以只改个名字也能用。

| 字段 | 留空时 |
| --- | --- |
| 名字 / 头像 / 一句话说明 | 只影响显示 |
| 系统提示词 | 用设置页的系统提示词 |
| 模型 | 用当前模型（也可以钉死某个模型或某个提供方） |
| 温度 | 跟随全局温度（打开「单独设置温度」才用滑块的值） |
| 工具 | 全部可用（在助手的编辑页里把不想给的取消勾选） |

面板里点卡片＝切换，点右上角铅笔＝编辑；至少要留一个助手，所以最后一个删不掉（会直接告诉你为什么）。头像是可以用系统照片选择器上传的（不需要存储权限），会自动缩到 256px 存进私有目录，消息卡、流式气泡、空状态、助手列表都跟着变。模型也可以自己调 `create_assistant` 新建一个助手。

### 工具

内置工具由 [ToolRegistry](app/src/main/java/com/suixing/agent/tools/Tool.kt) 注册，分组由工具包自己声明。下表列出当前内置工具；实际可用列表还会随助手禁用项、MCP 和插件变化，可在应用的工具页查看。

| 分组 | 工具 |
| --- | --- |
| 系统 | `device_info` `list_apps` `open_app` `open_url` `clipboard_read` `clipboard_write` `memory_write` `memory_read` `profile_write` `profile_read` |
| 文件 | `read_file` `write_file` `edit_file` `deliver_file` `list_dir` `find_files` `grep_files`（前三个与 `list_dir`/`find_files`/`grep_files` 都在应用内执行，不 fork 进程；`mkdir`/`stat`/`mv`/`rm` 直接用 `run_shell`） |
| 界面操作 | `ui_dump` `ui_screenshot` `ui_tap` `ui_long_press` `ui_swipe` `ui_click_text` `ui_type` `ui_type_into` `ui_key` `ui_current_app` `ui_wait` |
| UI自动化 | `ui_virtual_screen` |
| 后台任务 | `job_start` `job_list` `job_output` `job_kill` |
| 定时提醒 | `schedule_create` `schedule_list` `schedule_update` `schedule_delete` |
| 技能 | `skill_list` `skill_read` `skill_save` `skill_download` |
| 网络 | `web_fetch` `web_download` `web_search` |
| 浏览器 | `browser_open` |
| 任务清单 | `todo_write` `todo_read` |
| 目标 | `goal` `goal_read` `goal_resume` `goal_update` |
| 语音 | `speak` `stop_speaking` |
| Shell | `run_shell` `app_action`（start / force_stop / clear_data / uninstall / disable / enable / info / permissions / install）`settings_get` `settings_put` `bash` |
| 其它（未声明分组） | `create_assistant` |
| 会话 | `get_session_status` |
| 交互式终端 | `terminal_open` `terminal_list` `terminal_read` `terminal_write` `terminal_interrupt` `terminal_close` |

- 另有引擎自己拦截的**虚拟工具** `compress_context`（手动压缩上下文），以及动态接入的 MCP 工具 `mcp__服务器名__工具名` 与插件工具 `<插件id>_<工具名>`。
- `get_session_status` 让模型随时能问「现在用的是哪个模型、哪个接口、上下文窗口多大、当前助手是谁、会话总数多少」——它是**只读**的，不碰会话内容。
- 文件工具的默认工作目录是 `Android/data/com.suixing.agent/files`（应用外部私有目录，不需要任何存储权限）；`~` 即该目录，绝对路径原样使用，相对路径里带 `..` 直接拒绝。
- 工具输出太长会被「溢写」到 `filesDir/toolout/`（保留头部，附一条让模型改用 `read_file` 去读的提示），不撑爆上下文。
- **工具审批**三档：自动运行 / 每次询问（默认）/ 禁止。被记住的「总是允许」与「总是拒绝」都可在一键清除。
- **并行工具数**可调（默认串行）；只有「自动运行」档才并行，「每次询问」档一次只问一个。
- **哪些工具能并行由工具名决定，不看运行时能力**（`agent/ToolBatching.kt`）：`ui_*` 手势与 `run_shell` / `app_action` 各自独占一组、前后都是屏障；纯读类（`read_file`、`grep_files`、`ui_dump`、`ui_screenshot`…）照旧并行。两个手势并发 = 一个按在另一个刚滑走的位置上，同一个 shell 会话里并发提交两条命令 = stdout 互相插队。
- **工具目录在一个 run 内冻结**：能力中途丢失时工具仍留在表里，执行前复核并返回明确错误；新启用的能力追加到末尾。这是保住 prompt 前缀缓存的关键——目录每轮重拼会让缓存命中率崩掉。
- **写类操作读回核验**：`settings_put` 写入后立刻 `settings get` 读回，回报 `before` / `after` / `verified`。`settings put` 退出 0 不等于生效（SELinux 拒绝、namespace 写错、写到了别的 user 都会静默失败），所以命令成功与「真的改了」是两件事。
- **敏感数据不进会话记录**（`data/TranscriptRedaction.kt`）：`clipboard_read` 的结果、`ui_type` / `ui_type_into` / `clipboard_write` 的参数，**这一轮发给模型的仍是原文，落盘时替换成占位说明**。`run_shell` 与 `read_file` 刻意不屏蔽——它们能读到的东西无限广，一刀切会把会话记录掏空。
- **子任务配置与查看**：在「设置 → 子任务」管理助手、模型、审批、工具及动作范围、轮数和时限模板；主任务运行时，从聊天输入栏创建子任务并查看实际配置。可以切换查看完整过程和处理审批，已完成的记录仍可重看；停止父任务会取消子任务，正常结束会先等待子任务完成。
- **重复调用提醒**：运行中用内存账本记录工具调用的结果和参数哈希，遇到相同调用反复得到相同结果时提醒模型换方法；正常轮询不触发，提醒不会强制终止。停止后显示本次已记录的调用数、失败数和最后工具。
- **文件改动与交付**：回复下方汇总实际写入、编辑和下载的文件，可展开查看、预览、打开、分享或复制路径；已知统计按累计替换行显示。通过终端生成的文件可调用 `deliver_file` 显式交付，验证现有文件后显示文件卡片。
- 界面操作类工具走无障碍通道，Shell 类工具走 shell 通道，权限档次见下。

**联网**：`web_fetch` 抓网页（HTML 自动转纯文本，带编码嗅探，1MB 上限）、`web_download` 存文件到本机、`web_search` 搜网页。搜索默认走内置的 DuckDuckGo 抓取，零配置但容易被限流；想要稳定就在「设置 → 网络与语音」里填一个 Tavily 兼容接口（地址 + Key），`web_search` 会自动改走它。

**内置浏览器**使用 Android WebView。可从聊天右上角菜单打开，也可直接打开聊天中的网址或文件页里的 HTML。本地页面支持同目录和子目录下的相对资源。JAgent 在前台时，Agent 可通过 `browser_open` 传入 `target`，值为 HTTP(S) 网址或本地 HTML 文件路径。工具按当前会话的审批规则运行，返回页面地址、标题和最多 12,000 字符的渲染正文。

### 模型

接口只要兼容 OpenAI 的 `/chat/completions` 就能用（DeepSeek、通义、Kimi、OpenRouter、vLLM、Ollama、局域网自建反代都行）。另外两种协议也在同一处选：**Anthropic Messages**（`/v1/messages`）与 **OpenAI Responses**（`/responses`）。

**多个接口**：一个地址一个「提供方」，设置页顶部用胶囊切换，`新建` 加一个、`删除` 去掉当前这个。切换提供方等于把它设为当前接口——地址、Key、模型一起换过去，不用来回改。

**不用手打模型名**：填好接口地址和 Key，点「获取模型列表」，JAgent会去请求 `{地址}/models`，把返回的模型按上游厂商分组列出来（聚合反代返回的 `deepseek/deepseek-chat`、`openai/gpt-4o` 会自动归到 `deepseek`、`openai` 两组，没有前缀的归到「其他」）。**可以多选**，每组还能一键全选；勾中的模型才会出现在模型切换器里。

- **地址写 `.../v1` 就行**，不用补 `/chat/completions`；补了也认。
- **局域网自签名证书**：如果你的反代是 `https://192.168.x.x:端口/v1` 这类自签证书，安卓会以 `Trust anchor for certification path not found` 拒绝。打开「设置 → 模型与生成 → 允许自签名证书」即可放行（只对模型请求生效，且只跳过证书校验，不影响别的）。更省事的办法是把地址写成 `http://`（应用已允许明文流量），或者在手机上把该证书装进系统信任库。
- **报错说人话**：401 会说「API Key 不对或已失效」，404 会提醒地址要以 `/v1` 结尾，连不上会说「检查地址和网络」，证书问题会直接告诉你打开上面那个开关；被截断的流会明确说「这一轮超过 10 分钟被中断」。
- **失败自动重试**（默认开）：只对连接重置、超时、5xx 与 429 重试，429 优先用服务端的 `Retry-After`。中途断流仍在重试次数内时，会撤回本轮已显示的部分内容后重新请求；次数用尽则保留部分内容并标记中断。用户点停止立刻结束等待。
- **上下文自动压缩**：上下文接近窗口上限时（阈值 20%–95%，默认 80%）把较早的对话压成摘要，摘要只进请求不落盘。也可以在输入框的「+」里手动「压缩上下文」。

**生成参数**（设置页「模型与生成」）——这几个都是加法：留默认就跟随接口自己的行为。

| 项 | 作用 |
| --- | --- |
| 显示思考过程 | 只控制画不画。关掉不代表不让模型思考，思考强度照旧生效 |
| 思考强度 | 对应接口的 `reasoning_effort`，七档：默认 / minimal / 低 / 中 / 高 / xhigh / max。不支持的模型会忽略这一项 |
| 上下文窗口（tokens） | 这个模型一次能读多少 token，可写 `128k` / `1m`。**按模型逐条配置**，上游 `/models` 报过窗口的会自动填上；没报过的落到全局默认 256k（保守上界，不是「不限」——0 会让压缩阈值失效）。它也决定输入框那行圆环的分母 |
| 上下文条数 | 每次请求只带最近多少条消息，默认不限。历史很长时调小可以明显提速、省钱 |
| Top P | 核采样，1.00 表示不过滤，一般不用动 |
| 最大输出 tokens | **按模型配置**（全局与提供方级的旧字段已退役，老文件里的值会自动搬进按模型的表）。0 或缺席＝不说，由模型/端点默认决定 |

温度在「模型与生成」卡片里；每个助手还可以单独覆盖温度与提示词。模型切换器里的思考强度滑杆是**按会话**记的，不会把别的会话也改了。

### 扩展

「工具」页有四个标签：**工具 / 技能 / MCP / 插件**。

**工具**页是只读总览：可以搜索、看每个工具的名字、用途和它需要的权限；全局没有「禁用某个工具」的开关，唯一的禁用名单是按助手存的（去那个助手的编辑页取消勾选）。

**MCP（外挂工具）** 可以接入任意 [Model Context Protocol](https://modelcontextprotocol.io/) 服务器，接入后它提供的工具会和内置工具并列出现在模型面前，同样走审批闸门。两种传输方式：

| 传输 | 填什么 | 适用 |
| --- | --- | --- |
| `stdio` | 一条启动命令，如 `python /sdcard/mcp/server.py` | 服务器是个本地进程，JAgent把它当子进程跑，用管道收发换行分隔的 JSON-RPC |
| `http` | 服务器地址，如 `http://127.0.0.1:3000/mcp` | 服务器跑在 Termux、电脑或公网上（兼容 `streamable HTTP` 与 SSE 响应） |

- 工具名形如 `mcp__服务器名__工具名`，超长会自动截断并加短哈希防撞名（OpenAI 的函数名上限 64 字符）。
- 连接断了会后台指数退避重连（2s 起、最多 5 次），期间工具调用会返回「MCP 连接中断，正在后台重连」。
- 关于 stdio 的现实约束：安卓上子进程以应用自己的身份运行，读不到 Termux 的私有目录（`/data/data/com.termux` 是 0700）。所以手机本机跑 stdio 服务器有两条实用路径——把脚本放在应用能读的位置（如 `/sdcard`），或者设备已 root 时用 `su -c "node /data/local/tmp/server.js"` 借 root 跑。跑在 Termux 里的服务器更推荐走 `http`。
- 「测试」按钮会用一次性连接做完整握手（initialize → tools/list）并报出服务名、协议版本与工具数量，不会注册任何东西。

**技能（外挂知识）** 是写给模型看的操作手册——一段固定流程、一套规范、某个 App 的用法。和 MCP 的区别在于：MCP 给的是**工具**，技能给的是**怎么做**。

放在 `Android/data/com.suixing.agent/files/skills/` 下，两种形态都认：

```
skills/
├── daily-checkin/SKILL.md      # 一个文件夹一个技能
└── 修图规范.md                  # 或直接放一个 .md 文件
```

`SKILL.md` 的格式是 frontmatter + 正文：

```markdown
---
name: 每日签到
description: 打开某 App 完成签到，用户说「签到」时使用
---

1. 用 open_app 打开「XX」
2. 用 ui_dump 找到「签到」按钮并 ui_click_text 点击
3. 用 ui_dump 确认结果，截图回报
```

**为什么装很多也不占上下文**：系统提示词里只放技能的名字和 `description`，正文要用时由模型调用 `skill_read` 现读。所以 `description` 要写清「什么时候用」，模型才判断得出来。

「工具 → 技能」页可以查看全文、逐个开关、从系统文件管理器导入一个文件夹（批量）或一个 `.md`、从链接导入（超过 2 MB 的文件自动跳过）。导入的技能**默认关闭**，看过内容再打开开关；模型自己用 `skill_save` 存出来的技能默认开启。

**插件** 是一个 zip 包（包里有 `manifest.json` 和若干文件；选文件时选任意文件都行，由校验器判断它是不是插件）。装上去之前会先校验并把「会执行的内容」逐条摆出来给你确认；装好后可以单独开关、填它需要的环境变量（密钥写进 `env.json`，权限 0600）、看它注入了什么上下文、随时卸载（卸载进回收区，保留 7 天）。

- 清单字段：`id` / `version` / `displayName` / `description` / `author` / `env` / `tools` / `hooks` / `context` / `deps`。
- 命名规则：`id` 小写字母开头、只含小写字母 / 数字 / 横杠、≤32 字、不含点号；工具名同规则但可含下划线；注册名是 `<id>_<tool>`。
- 工具的执行方式只有两种：`http`（自定义请求模板）或 `shell`（本地命令，可声明需要 root）。
- 钩子目前只有 `tools/pre-execute` 一个事件，可以否决、要求确认或只记一条日志。
- 上下文注入支持 `{{device.model}}` `{{device.battery}}` `{{device.storage_free}}` `{{time.now}}` `{{foreground.app}}` 这几个变量。
- 插件按能力分四级：L1 只有说明、L2 带 `INSTRUCTIONS.md`、L3 带脚本或资源、L4 有依赖。

### 系统

**四档能力**（对应「能力」页的四张卡）——四档是叠加的：标准档人人都有，拿到 Shizuku 就自动拥有无障碍的能力，root 又覆盖前两档。

| 档位 | 获取方式 | 能做什么 |
| --- | --- | --- |
| 标准档（默认） | 装上就有，不需要任何授权 | 聊天、记忆、待办、定时、技能、网络与文件工具 |
| 无障碍 | 系统设置里打开「JAgent · 屏幕操作」 | 读屏（UI 树 dump）、截图、点击、长按、滑动、输入文本、按键 |
| Shizuku（ADB 级） | 安装 [Shizuku](https://shizuku.rikka.app/) 并授权JAgent | 以 `shell` 身份执行 `am` / `pm` / `input` / `dumpsys` / `screencap` 等，可读写 `Android/data` 与 `/sdcard` |
| Root | 设备已 root | `su -c` 执行任意命令，直接读写系统文件 |

- 执行档次可以固定（「点已选中的那一档可回到自动」）。固定某一档时只走那一档，不可用时只向下退，绝不偷偷升到 root。
- 能力探测的结果会落盘：冷启动不再触发 superuser 弹窗，只有缓存不存在或你点「检测」时才重探。Shizuku 与无障碍的状态在回到前台时刷新。
- 没开也不会崩——相关工具会返回「权限不足 + 怎么开」的提示。
- 「所有文件访问权限」是另一条独立的授权，用来在文件页访问 `/sdcard`；拿不到时可以用 Shizuku 或 root 走全盘。

**悬浮窗控制台**：agent 跑起来时，屏幕上有一个可拖动的悬浮球，点开是一块面板，显示当前跑到哪了，有「停止」按钮和一个插话输入框，还能「回到对话」。抽屉里那一行既是开关也是授权入口。UI 自动化期间隐藏悬浮球及展开面板，结束后按原显示设置恢复。

**自动化提示**：独立于悬浮窗控制台，固定在屏幕顶部居中，显示当前操作或“正在思考”，可停止对应任务。提示与边缘光在整轮任务中保持，主屏截图只在实际取帧时短暂避让。「UI 自动化」页可分别控制提示与边缘光，以及它们在 JAgent 前台是否显示。

**任务清单**：模型做多步任务时把步骤记下来，分「进行中 / 待办 / 已完成」；聊天页输入框上方的待办行点开就是完整清单。

**定时任务**：到点自己跑的一条提醒。`SchedulerService` 一次只挂一个闹钟（最近的那条），响完重排；开机、校时、换时区、换包之后都会重新排。错过的一次性提醒会标成「已过期」，不会补响。

**记忆**（模型在任务里主动记下的键值对）与**用户画像**（模型定期从对话里读出来的滚动摘要，`filesDir/profile.md`）是两回事：前者由模型自己决定记什么，后者按「画像整理间隔」定期重写，并且每次请求都注入提示词。画像页可以手动改，也可以「重新总结」。

**用量**页给的是 token：累计 tokens、会话数、最长单轮、近 30 天的每日柱状图、按模型的分布。

**性能**页分三段：最近若干轮的首字延迟 / 整轮耗时 / 缓存命中 / 输出速度均值；设备实时（CPU、GPU、帧率、内存、Java 堆、线程）；会话健康（p50 / p90、抖动、无 usage 回报的轮数、慢轮）。

**文件**页可以浏览三个根：工作目录（`Android/data/com.suixing.agent/files`）、`/sdcard`（需要「所有文件访问权限」）、插件目录。支持面包屑导航、上一级、刷新、文本预览与复制（预览上限 20KB）。这一页是只读的——要改文件走工具。

MIUIX 主题下，「切换目录根」菜单在文件页内打开，卡片离窗口左右安全边缘至少 16 dp。返回手势先关闭菜单。

**会话管理**可以打开、导出（SAF 选位置，导出 JSON）、删除会话。

## 构建与出包

需要 **JDK 17** 与 Android SDK（`platforms;android-37.2`，以及与它配套的 build-tools 37.x）。SDK 路径写在 `local.properties` 的 `sdk.dir`（该文件不入库）。

原生构建固定 **NDK 28.2.13676358**、**CMake 3.22.1** 和 **Rust 1.100.0**。先独立准备工具链与锁定依赖缓存；CMake 会检查目标是否已安装，Cargo 在 Android 构建中使用 `--release --locked --offline`，不会自动下载 Rust 或依赖：

```bash
sdkmanager "ndk;28.2.13676358" "cmake;3.22.1"
rustup toolchain install 1.100.0 --profile minimal
rustup target add --toolchain 1.100.0 aarch64-linux-android armv7-linux-androideabi x86_64-linux-android i686-linux-android
cargo +1.100.0 fetch --locked --manifest-path app/src/main/rust/suixing-search/Cargo.toml
```

Rust crate 保留目录名 `app/src/main/rust/suixing-search`，承载下列核心模块；第三方依赖的确切版本与校验由 `Cargo.lock` 锁定，许可证见[第三方声明](THIRD_PARTY_NOTICES.md)。CMake 为四种 ABI 构建同一份启用 `lto = "fat"` 的 Rust 静态归档，连同全部 C++ JNI 桥接与终端内核合并链接为单一 `libsuixing_search.so`（`-fvisibility=hidden`、`--gc-sections`、`--icf=safe` 与 16 KB 页对齐），计算与终端仿真核心使用 Rust，C++ 承担 JNI 桥接，Rust 中间产物留在构建目录。

| 入口 | Rust 执行范围 | Kotlin / Android 边界与兼容处理 |
|---|---|---|
| `grep_files` | 普通文本的批量字面搜索；支持区分大小写，以及查询和文件均为 ASCII 时的忽略大小写 | 正则、Unicode 忽略大小写、无效 UTF-8、读取条件变化与不可无损表示的输入交回 Kotlin；权限、候选遍历和输出格式由 Kotlin 持有 |
| `find_files` | 深度优先目录遍历、访问数 / 深度 / 命中数 / 时间预算与 ASCII 名称、glob 匹配 | Unicode 和特殊 glob 谓词回调 Kotlin；无法表示的系统文件名或过大响应使用 Kotlin 后备；权限、根路径解析与结果格式保留 |
| 用量刷新 | 从确定 generation 的只读 FD 读取已提交 JSONL 区间，仅投影角色、时间、模型与 token，并返回消息数和字节水位 | 不兼容 schema / Unicode 或超预算的完整切片使用同 FD 的 Kotlin 解码；日期、缓存、删除前归档、写入、日志提交与恢复继续由 Kotlin 管理 |
| SSE（OpenAI / Anthropic / Responses） | 增量处理 SSE 行、事件边界、结束标记及 JSON 节点 | 不支持的事件 payload 交回 Kotlin，库不可用时在读流前选择 Kotlin；已发送事件不重放，网络请求、取消与 `StreamTurn` 保留原生命周期 |
| Markdown | Rust 批量冷解析与流式尾块解析、行内文本/样式/链接扫描、图文切段；代码续接只检查新增字符，图片返回 UTF-16 范围 | Kotlin 持有已完成块、表格行身份与展示字符串；不兼容文档使用原解析器；Compose 布局、字体、注解与点击回调保留 |
| 会话 JSONL | Rust 在已提交 FD 区间分块扫描、批量解码 JSON 树、查找消息 ID 与轮次切窗 | Kotlin serializer 保留字段默认值和类型语义；原扫描探测范围、提交边界与损坏记录报错保留；元数据、追加/换代和恢复由 Kotlin 管理 |
| 转录分组与分页 | Rust 选择回答分支、分配工具与插话归属、生成气泡分组和分页索引 | 正文、图片与原消息引用留在 Kotlin；时间标签、展示对象、阅读位置与 Compose 状态由 Kotlin 持有 |
| 交互式 PTY | Android PTY 创建、FD 读写与 poll、窗口尺寸、进程组信号、等待退出和关闭 | JNI 转换参数、字节及错误；终端会话、前后台服务、页面与权限保留 Kotlin，加载或系统调用失败按终端错误路径处理 |
| 终端 VT/ANSI | Rust 字节解码、控制序列、主/备用屏、滚屏缓冲、尺寸重排、选词、字符宽度、粘贴与鼠标协议；统一样式行保留一个值 | 平台 Unicode 分类、键盘适配和回调保留 Java；Canvas 使用批量可见行及宽度缓存，移除会话记录时释放原生缓冲 |
| `read_file` / `edit_file` | 有界文本读取、行裁剪与 UTF-16 revision；精确匹配、非重叠替换及结果大小检查 | 读取保持同一个已打开 FD；Unicode 不兼容读取回同 FD 后备；权限、乐观 revision 检查、原用户文件写入与文件活动记录由 Kotlin 执行 |
| 共享 JSON 解码 | 对象、数组和原始值的受限原生 JSON 树解析，接入会话、设置、用量、插件和其它存储读取 | 原 Kotlin serializer / Json 配置仍决定字段默认值、枚举、未知字段与类型；不兼容语法、Unicode 或超预算时使用原解析器 |
| JSON 文档编码 | 整份文档的结构遍历、字符串转义、UTF-8 长度与有界分块输出；HTTP 与 compact JSON 字节存储共用 | Kotlin 构建类型化 JsonElement 与字符串引用池；Base64 通过引用分段使用。网络、IO 异常及原子提交留在 Kotlin；prettyPrint 和 DataStore 字符串保留原格式 |
| 上下文与退出规则 | Token 字符估算、历史预算裁剪、工具截图预算、重试与运行终态动作选择 | Kotlin 缓存核对完整估算输入，保留消息模型、错误原对象、事件 / 统计 / 状态回调顺序与协程所有权 |
| 记忆提示词 | UTF-16 键排序、前 40 条选择、每条 400 单位裁剪和提示文本构建 | 不可变快照缓存与磁盘内容摘要由 Kotlin 管理；原子写成功才更新缓存，字符串不经过有损 UTF-8 往返 |
| 用量聚合 | 增量 day/model/dailyModel 合并、全局 totals/coverage/deletedCoverage、窗口汇总排序、会话连续 run 统计 | 日期、source/generation 与 byte 水位、归档和事务提交留在 Kotlin；保留 known/unreported、负值及 JVM 整数规则 |
| 上下文组装 | 按批次生成历史重放描述、摘要正文、工具说明和上下文压缩专用文本 | 保留原消息/图片引用；工具摘要输出沿用 2000 个 UTF-16 单位截取和原文案；压缩切点、checkpoint 与提交由 Kotlin 管理 |
| Skill 文档与目录 | frontmatter 范围与 name/description、固定单行清洗、整批 catalog 文本 | 文件发现/排序、安装、enabled/origin、路径与执行校验保留；敏感 Regex/Unicode 空白和超预算整操作回 Kotlin |
| 列表分区与顺序 | 大批次置顶/普通分区、稳定时间顺序和顺序表过滤，返回原 source 索引 | UI 与原对象留 Kotlin；小批次先走原路径，自定义 Set 的会员语义保留；不改变原视觉、重复 ID 与手动顺序规则 |
| 核心摘要（SHA-256） | FIPS 180-4 字节流 SHA-256（`sha256` / `core_ops`）复用至记忆、子智能体、用量存档、账本与本地图/缓存键 | 库不可用时回退 JVM `MessageDigest`；大文件流式分块哈希仍留在 JVM |
| 运行重复账本 | 内存账本状态、轮询与连续同果检测、SHA-256 参数归一化及无正则 `job_list` 耗时剥离（`run_ledger`） | 会话结束统一释放原生句柄；宿主 JVM 测试及超限输入回退原 Kotlin `RunLedger` |
| 工具入参预览 | 严格 JSON 工具入参敏感键脱敏、凭据打码与 512 UTF-16 单位预览（`tool_preview`） | 宽松/畸形 JSON、非 ASCII 空白与控制字符通过状态码 `4` 回退原 Kotlin 正则格式化 |
| 插件校验与模板引擎 | 危险 Shell 黑名单与 `rm -rf` 前缀扫描、`{{var}}` 提取及单趟 JSON 引号态模板渲染（`plugin_ops`） | `ManifestValidator` 与 `PluginRuntime` 保留 JVM 正则回退、异常 UTF-16 与自定义回调路径 |
| 接口载荷与 SSE 工具增量 | `/models` 与报错体 JSON 提取、JSON 对象判定（`llm_ops`）及 SSE 三协议 `tool_calls` 增量直接投影（`sse_stream`） | 不支持的事件树、语法或状态码 `4` 交回 Kotlin 解析与 `StreamTurn` |
| 文件变更观测 | 有界目录快照、SHA-256 变更检测、重命名核验与逻辑行增删统计（`file_observe`） | 权限、工作区根目录选择与原生不可用回退由 Kotlin 持有 |
| 语音文本清洗 | `Speaker` 朗读文本多阶段 Markdown 清洗与空白归一化（`speech_clean`） | 含 `\r`、非 ASCII 空白或超限输入回退原 Kotlin 正则管线 |
| UI 树与网页正文 | 无障碍 XML 交互节点解析与焦点包名提取（`ui_dump`）、HTML 去标签/实体解码与 DDG 结果解析（`web_html`） | 异常编码、超限与不兼容结构通过状态码 `4` 回退 Kotlin |

**仓库现在带 `gradlew` / `gradle/wrapper/`**（0.8.4xx 起补上的），wrapper 固定 **Gradle 9.8.2**——AGP 9.4.1 要求 Gradle 9.x。本地直接 `./gradlew` 即可，不再需要一个已解包的 Gradle 发行版。

```bash
# 编译 Kotlin 和四种 ABI 的原生库，不出包
./gradlew :app:compileReleaseKotlin :app:externalNativeBuildRelease

# 单元测试（源码位于 app/src/test，本次运行的测试数与结果以 Gradle 报告为准：
# 协议层往返、HTML 转纯文本、Markdown 解析与增量复用、
# 工具批次的并行判定、敏感数据屏蔽、会话日志的追加/换代/自愈、接口报错翻译、
# 提供方与模型分组、消息分叉的选取逻辑等，无需设备）
./gradlew :app:testReleaseUnitTest
# 报告 app/build/reports/tests/testReleaseUnitTest/index.html

# 出包（只出 release）
./gradlew :app:assembleRelease
# 产物 app/build/outputs/apk/release/app-release.apk
```

- 本机（Windows）没有 `gradle` 也不在 PATH 时，用一个**转发脚本**把 `gradlew.bat` 指到已解包的 Gradle（脚本只做一件事：设好 `JAVA_HOME` / `GRADLE_USER_HOME` 后 `call` 真实的 `gradle.bat %*`），任何 gradle 任务都能透传。转发脚本放在仓库之外，不入库。
- **CI 跟仓库 wrapper 走**：`.github/workflows/android.yml` 用 `gradle/actions/setup-gradle@v6` + `./gradlew`，不再由 `gradle-version` 钉死版本，Gradle 版本只由 `gradle/wrapper/` 决定（曾经出现过的 `Minimum supported Gradle version is 9.6.0` 已修）。
- **出包纪律**：只出 release，不构建 debug——debug 的 `applicationId` 带 `.debug` 后缀，装上去会变成另一个应用。打包要等放行。
- 装机前必须 `aapt dump badging` 核对 APK 的 `versionName` / `versionCode`（历史上出过一次「构建没跑、把旧包当新包装机」的事故；几个版本的 APK 字节数完全相同，光看大小分不出来）。发错了用 `gh release upload --clobber` 覆盖附件。
- 推送到 GitHub 后 [Android 工作流](.github/workflows/android.yml) 会自动跑 Release 单元测试并上传报告，再执行 `:app:assembleRelease`，上传 `suixing-release` APK artifact。
- release 用仓库内的 `app/sideload.keystore` 自签（alias / 密码都是更名前的 `lingshu`。**不要改**：keystore 就是用这个名字生成的，改了等于换签名，已装的版本将无法覆盖安装）——这是自用侧载包，不是上架包；该 keystore 必须入库，否则覆盖安装会失败。**由此带来的安全含义（签名不等于来源证明）与校验方法见 [SECURITY.md](SECURITY.md)。**
- release **已开 R8**（`isMinifyEnabled = true` / `isShrinkResources = true`，见 `app/build.gradle.kts`）：
  APK 从 **18,556,906 B（0.8.613，未开 R8）** 降到 **5,272,728 B（0.8.614 起）**；
  0.8.624 实测 5,275,144 B。其中约 4.2MB 是去掉 `material-icons-extended` 的收益，
  其余来自 R8 删未使用代码 + `shrinkResources` 收资源。
  `proguard-rules.pro` 里的 `@Serializable` 与 Shizuku keep 规则因此真正生效；
  **改动这些规则后必须真机冒烟**（单测跑的是未混淆类，拦不住运行期反射）。

## 目录结构

```
app/src/main/java/com/suixing/agent/
├── MainActivity.kt              入口：edge-to-edge、主题、导航
├── SuixingApplication.kt        初始化 Core
├── core/Core.kt                 全局单例（settings / chats / capabilities / skills / speaker / tools / mcp / plugins / perf）
├── data/                        设置（DataStore）、会话存储（meta + JSONL 追加日志）、助手、画像、记忆、
│                                待办、定时、任务日志、用量、性能、MCP 配置、权限记忆
│   ├── ChatStore.kt             日志读写：追加 / 换代 / 切窗 / 自愈
│   ├── ChatRepository.kt        会话门面：列表只持 meta，正文按需读
│   ├── MessageCache.kt          最近打开的会话正文 LRU
│   ├── OffsetCache.kt           消息 id → 日志字节偏移（免全文件扫描）
│   ├── SecretBox.kt             API Key 的 Keystore 加解密
│   ├── LiveMetrics.kt           运行中的实时指标快照
│   ├── ConversationReads.kt     阅读位置
│   ├── ConversationViewports.kt 每会话的滚动位置 / 书签持久化（删会话时清理）
│   └── TranscriptRedaction.kt   落盘时的敏感数据屏蔽
├── capability/                  能力探测：无障碍状态、Shizuku 绑定、root 探测、Shell 执行
├── service/                     无障碍服务、前台保活服务、悬浮窗控制台、定时任务服务、开机广播
├── tools/                       工具层：Tool 契约、ToolRegistry 与内置工具包
├── mcp/                         MCP 客户端：协议、stdio/http 传输、连接管理
├── plugins/                     插件：清单模型、校验、运行时（工具 / 钩子 / 上下文注入）、安装与启用
├── skills/SkillStore.kt         技能库：扫描 / 解析 frontmatter / 导入与开关
├── voice/                       录音转写与系统 TTS
├── llm/LlmClient.kt             OpenAI / Anthropic / Responses 兼容的流式客户端
│                                （SSE + tool_calls 组装、思考流、模型列表、报错翻译、重试）
├── agent/                       AgentEngine 主循环：模型 → 工具 → 模型，含审批闸门、
│                                上下文压缩、工具输出溢写、插话与中断；另有画像摘要与请求图片预算
│   ├── ToolBatching.kt          哪些工具能并行（GUI/Shell 串行，纯读并行）
│   ├── CompactionPlan.kt        压缩切点规划
│   ├── HistoryTrim.kt           按 token 预算裁历史
│   ├── InjectedUserContext.kt   插话的包装文本
│   ├── PromptMessages.kt        系统提示与消息装配
│   └── ProfileSummarizer.kt     画像摘要
└── ui/
    ├── SuixingApp.kt            外壳：路由表、抽屉状态与全局 CompositionLocal
    ├── theme/                   配色（M3 角色与 Miuix 主题桥接）、排版、圆角、文件类型色
    ├── components/              通用组件、Miuix 适配器、主题感知图标映射（AppIcons）、品牌标记、服务商品牌矢量（ProviderBrand）、Markdown 渲染器、预解析注入（PreparedMarkdown）
    ├── drawer/                  抽屉：会话列表、行手势与长按菜单、拖动排序（DrawerOrderStore 落盘）
    ├── chat/                    会话页：转录虚拟列表、折叠块、工具条、输入区、滚动、
    │                            轮次导航条，以及
    │                            DeltaBuffer（流式增量缓冲）、LiveParts（流式增量规则）、
    │                            LivePinState（读历史时的钉住状态）、ConversationViewport（阅读窗口）
    ├── assistant/               助手面板（半屏）与助手编辑页
    ├── settings/                设置各子页、能力页、工具页、关于页、插件页、性能页、画像页
    ├── extension/               记忆页与技能页
    ├── onboarding/              首次引导（六页：欢迎、外观、供应商、模型、权限、就绪）与供应商预设
    ├── files/ tasks/ schedules/ usage/   文件、任务清单、定时任务、用量
```

- `dist/` 放本机的打包产物与发布记录，已在 `.gitignore` 里，不入库。

## 首次使用

**第一次打开会有一个引导页**（六页，支持顶部步骤条拖拽切换并可随时跳过）：欢迎 → 外观（主题 / 配色 / 深浅模式 / 字体 / 字号 / 圆角 / 回复样式）→ 选供应商并填接口与 Key → 选模型与思考强度 → 权限（按「要做什么 → 需要什么 → 缺了会怎样」讲）→ 开始使用（含收尾三拍 Portal Iris 进场过渡）。里面预置了 DeepSeek、智谱 GLM、OpenAI 兼容（自填地址）、本机 Ollama、月之暗面 Kimi、阿里百炼 · 千问、硅基流动、Anthropic Claude 八个接口，搭配官方 `lobe-icons` 矢量品牌徽标，点一下就预填地址与模型名。

跳过也没关系——没配 Key 一样能先逛逛，聊天会等你配好接口。**「设置 → 数据与关于 → 新手引导」**
可以随时再看一遍。

不用引导页的话，手动配也一样：

1. 安装 APK，打开「JAgent」
2. 「设置 → 模型与生成」→ 填接口地址（如 `https://api.deepseek.com/v1`）、API Key → 点「获取模型列表」，勾选要用的模型（可多选，按上游厂商分组）→「测试连接」→「保存」（局域网自签证书见上一节）
3. 「能力」→ 打开无障碍服务（不开也能聊，但用不了 UI 自动化）；想要 ADB 级能力就装 Shizuku 并授权
4. 回会话页，直接说人话，例如「打开微信，给文件传输助手发一条『你好』」

> **API Key 存在哪**：用系统 Keystore（AES/GCM）加密后存在这台手机上，密钥不随应用数据走 ⇒
> 换机后需要重填一次。这是「更保密」与「换机免重填」之间的取舍，取前者。

## 已知限制

- 无障碍截图需要 Android 11 (API 30) 及以上；低版本 `ui_screenshot` 会返回失败提示
- 国产 ROM 可能把第三方应用加进无障碍黑名单（vivo/OriginOS 等），此时无障碍工具不可用
- 安卓 16+ 的「高级保护模式」会拦截未知来源安装并限制无障碍，请勿开启
- Shizuku 在设备重启后需要重新启动（无线调试或 root 方式）
- stdio 方式的 MCP 服务器读不到 Termux 的私有目录（见上面 MCP 一节）

## 性能与稳定性（v0.8.4xx 起）

这一轮把「感觉慢、数字乱跳、偶发闪退」当作主线做了一轮收口，几处值得写下来：

- **流式渲染三层节流**：模型 delta → `DeltaBuffer`（合并后按拍发布）→ 打字机（恒定揭示速度，不按积压量加速）。生成速度 100~200 字/秒，任何「追得上」的加速都会让积压多时一次吐出成整块。块的真伪只按「诞生 500ms 内第一次组合」判定：刚出现的块从 0 打，早就存在的块直接给全文。
- **会话列表只读 meta**：抽屉只画标题，不物化正文。10 个会话 54 MB 全部物化曾让 RSS 到 413 MB。正文按需读：打开会话取最近 12 轮、喂模型从最后一个 checkpoint 往后、导出取全文。
- **工具目录在一个 run 内冻结**，不每轮重拼——这是保住 prompt 前缀缓存的关键（日常缓存命中率约 95%）。
- **统计只认实测**：上下文圆环的分子优先用网关回报的 `prompt_tokens`，只有整个会话从没被报过用量才用 `/4` 估算兜底并标「约」。落盘的 `meta.totals.contextTokens` 是会话级权威值，不受「最后一条消息有没有 usage」影响。
- **写类操作读回核验**，未生效时回报 `verified=false` 并明确告诉模型「请勿假设已修改」。
- **敏感数据不进转录**：剪贴板读取的结果、文本输入类的参数，当轮给模型原文，落盘换成占位说明。

### 0.8.5xx：审计后的第二轮

对全仓 5.8 万行做了一次只读审计（147 项），逐项复核后 115 项已修，其后又收口了 19 项残留。用户能感觉到的几处：

- **转录回到虚拟列表**：按消息 id 取 `key`、按角色取 `contentType`，配 `LazyLayoutCacheWindow`。上一版为了消掉滚动时的首次组合开销，把整页装进单个 `item`——代价是行数随「加载更早」线性累积、最终退化成全量组合。现在滚出视口的行不再常驻。
- **打字不触发整屏重组**：草稿文本从顶层 `ChatUiState` 剥离，改由输入框自己订阅。按一次键只重组合输入框那一行，不再带动整个会话页。
- **抽屉滚动**：`onGloballyPositioned` 只在长按菜单打开时挂载，不再每帧给每个可见行写一次测量状态；拖动排序期间只更新预览顺序，松手才落盘。
- **冷启动不读盘**：`Application.onCreate` 不再 `runBlocking` 读 DataStore，主题模式改从一个几百字节的 `SharedPreferences` 同步读；DataStore 的收集器继续负责后续更新。
- **审批弹卡**：待审批请求带单调序号，显式取最早的一条，不再依赖 `Map` 的迭代顺序。

### 0.9.12 后续：多轮原生热路径收敛与 Compose 流畅度优化

- **无害 Rust 热路径扩迁**：在零新增外部依赖前提下，将文件观测（`file_observe`）、接口载荷提取（`llm_ops`）、SSE 工具调用增量投影（`sse_stream` 扩展）、语音清洗（`speech_clean`）、无障碍 XML 与网页正文提取（`ui_dump` / `web_html`）、统一 `sha256`、运行重复账本（`run_ledger`）、工具入参脱敏预览（`tool_preview`）及插件危险命令扫描/模板渲染（`plugin_ops`）迁入 `suixing-search`，全部分支严格保持行为一致与 Kotlin 回退。
- **Compose 重组与绘制层收口**：抽屉冻结复用 `GraphicsLayer` 与预建分级圆角，头像裁剪遮罩缓存 `EvenOdd` `Path`；工具调用/思考块按压叠加沉入 `drawBehind`，输入框键入回调与测量/阴影修饰符、`TurnScrubber` 颜色/度量、抽屉 `LazyColumn` 项动画及 `MarkdownText` 流式 LF 单趟归一化与块间距修饰符均完成记忆化/预分配，同时在 `LlmClient` / `JobStore` / `LiveMetrics` / `SkillStore` / `ShellTools` 等热点减少正则与中间集合分配。
- **列表小浮层上下留白**：列表型小浮层菜单（`PopupListPadding`、`ActionMenuStyle`、`MiuixActionMenuItem`）收紧上下边缘内边距，左右边缘维持原有留白。

### 0.9.13 后续：列表预取、绘制层动画下沉与 JAgent 配色细节打磨

- **热点列表预取与槽位细分**：为聊天主列表、抽屉会话列表、文件列表、设置通用脚手架（`PageListBackdropScaffold`）、子智能体会话与思考块虚拟列表接入 `LazyLayoutCacheWindow`；聊天列表 `contentType` 细分 `user` / `user-media` / `assistant-plain` / `assistant-rich` / `assistant-live`，与重行独立 `graphicsLayer` 共用 `isHeavyTranscriptRow` 判定。
- **绘制期动画与重组收敛**：`CircleActionContentButton` 背景色与 `MiuixFilterChip` 背景/描边过渡下沉至 `drawBehind` 并避免无阴影按钮订阅按压态，收窄 `ChatComposer` 审批图标与 `MiuixGlassHost` 的重组作用域；`UsageHeatmap` 移除 `BoxWithConstraints` 子组合改由单层 `Canvas` + `Modifier.layout` + `TextMeasurer` 绘制；`SuixingApp` 导航可见条目改用 `collectAsStateWithLifecycle()`，`FilesScreen` 复用 `ThreadLocal<SimpleDateFormat>`。
- **JAgent 配色细节打磨**：恢复 `MiuixThemeBridge` 的 `onSecondary` 映射并提亮默认主题深色开关圆钮，修复开关关闭态圆钮发黑问题；当 `surface == background` 时（如 JAgent 浅/深色）为聊天输入栏抬升一阶容器底色并补充 1 dp `outlineVariant` 细描边，拉开输入框与聊天主页层次。

### 0.9.14 后续：服务商品牌、六步引导重构、高刷与热路径深水区优化

- **服务商品牌图标与六步引导重构**：新增 `ProviderBrand` 与 8 套 `lobe-icons` 官方矢量图标（自定义端点保留紧凑首字母与自适应强调色），统一贯穿引导页与 `GenerationPicker`（分组展开/收起补全 `animateItem` 动画）；首次引导扩展为 6 步流程，新增「外观」步骤，支持进度条拖拽跳转（scrub）、弹性动画与触感反馈以及收尾三拍 Portal Iris 过渡。
- **抽屉渲染、高刷调度与 Compose 稳定性**：抽屉 AGSL 阴影按开合进度分条裁切跳过首页遮挡像素，配合 120Hz 零分配手势与按需回调挂载；全站交互表面、弹层、顶栏与设置控件统一标注 `preferredFrameRate(FrameRateCategory.High)` 与 `DefaultListCacheWindow` 列表预取，`MiuixThemeBridge` 字体与配色映射纳入分级缓存；新增 `app/compose_stability.conf` 并扩充 `@Immutable`/`@Stable` 标注降低 Compose 编译器未知/不稳定参数；`Tools` 分栏标签与 `Files` 面包屑导航并入列表滚动区。
- **冷启动减负、热路径调优与原生 `.so` 合并瘦身**：`MainActivity` 收口 `RootAppearance` 7 合 1 快照与 `ReportDrawnAfter`，`Core.init()` 非首帧子系统改 `by lazy` 并精准调优 `baseline-prof.txt`；终端与检索原生库合并为单一 `libsuixing_search.so` 并启用 Rust `lto = "fat"` 与符号/段裁剪；同步优化 `ChatRepository` / `ChatStore` / `NativeChatLog`、`Memory`、`Settings`、`UsageStore`、`OffsetCache`、`DecimalFormatters`、`JsonStreamingBody`、`LlmClient`、`SseFrames`、`TokenEstimates`、`AgentWireText`、`PromptMessages`、`HistoryTrim` 及 `MarkdownText` / `NativeMarkdown` 热路径。

## 贡献者

- [zeng6125-rgb](https://github.com/zeng6125-rgb)：项目维护与开发。
- [Codex](https://github.com/apps/chatgpt-codex-connector)：代码实现、问题修复与性能优化协作。

提交贡献记录见 [GitHub Contributors](https://github.com/zeng6125-rgb/suixing/graphs/contributors)。

## 开源许可与第三方声明

- 本项目自身的代码以 **MIT** 许可发布，见 [LICENSE](LICENSE)。
- 随 APK 分发的 **Bash 和 BusyBox** 保留各自的 GPL 许可，动态依赖的许可、完整声明与复现步骤见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)：
  - `lib/<ABI>/libbash.so` —— Android/Bionic GNU Bash 5.3.20，GPL-3.0-or-later；同目录携带 Readline、libandroid-support、libiconv 和 ncurses 动态依赖
  - `lib/arm64-v8a/libbusybox.so` —— BusyBox 1.38.0，GPL-2.0-only
  - 它们放在 `jniLibs` 并开启 legacy packaging，是因为 Android 10 起 `targetSdk >= 29` 不允许执行自己数据目录里的文件（W^X），唯一可执行自身文件的目录是 `nativeLibraryDir`。
- 图标来自 [Lucide](https://lucide.dev)（ISC License）；内置模型服务商品牌矢量图标改编自 [lobe-icons](https://github.com/lobehub/lobe-icons)（MIT License）。
- 功能设计参照了 [Operit](https://github.com/AAswordman/Operit)（LGPL-3.0）与 [Aether 扶摇](https://github.com/Zhou-Shilin/Aether)（GPL-3.0）的能力清单与交互约定，视觉取值参考了后者。本项目为独立实现，未复制上述项目的源代码。
- 应用内「设置 → 关于」页里有指向本仓库、发布页、问题反馈与构建说明的链接，以及上面这些项目的出处。
