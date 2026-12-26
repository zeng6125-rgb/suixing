# JAgent

纯本地运行的手机端 AI Agent。接入兼容的 LLM 接口后，可在设备端完成多轮对话、屏幕理解与 UI 自动化、文件读写、Shell / 交互式终端与实验性 SSH 远程操作、内置浏览器检索、定时任务执行，并通过插件、技能（Skill）与 MCP 自由扩展能力。

- **技术栈**：Kotlin + Jetpack Compose（Material 3，Compose BOM `2026.12.01` / Kotlin `2.5.20-Beta1` / AGP `9.7.0-alpha01` / Gradle `9.9.4`），可选 **MIUIX** (`0.9.5-rc06`) 主题，并通过 NDK/JNI 接入 **Rust `1.100.0`**（`suixing-search`）原生加速与终端仿真内核，图片加载基于 Coil `3.7.0`，实验性 SSH 基于 JSch。
- **许可协议**：项目自有代码采用 **MITNC-1.0（MIT + NO CLAUDE License，`LicenseRef-MITNC-1.0`，Source-Available）**，见 [LICENSE](LICENSE)；随包第三方组件适用各自原开源许可（见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)）。
- **目标平台**：Android `8.0`（`minSdk 26`）及以上，`compileSdk 37.2`、`targetSdk 37`；包名沿用 `com.suixing.agent`。
- **隐私与本地存储**：纯本地运行，无云同步与遥测；API Key 等凭据经 Android Keystore（AES/GCM）加密落盘（见 [SECURITY.md](SECURITY.md)）。会话采用 `chats/store/<id>.meta`（元数据与统计）与 `<id>.<gen>.jsonl`（增量追加日志），抽屉仅加载元数据、正文按需读取。
- **当前版本**：**0.9.23**（`versionCode 751`），支持启动/前台自动检测 GitHub 正式版并应用内下载安装，打包产物与更新说明见 [Releases](https://github.com/zeng6125-rgb/suixing/releases)。

## 首次使用

- **六步新手引导**：首次启动进入「欢迎 → 外观 → 服务 → 模型 → 权限 → 完成」六步引导（支持拖拽或点击顶部进度条跳转，亦可随时跳过），内置 DeepSeek、智谱 GLM、OpenAI 兼容（自填）、本机 Ollama、月之暗面 Kimi、阿里百炼 · 千问、硅基流动、Claude 八套模板与官方 `lobe-icons` 品牌徽标；随时可在「设置 → 数据与关于 → 新手引导」重新打开。
- **手动配置**：打开「设置 → 模型与生成」填写接口地址（填至 `/v1`）与 Key → 点击「获取模型列表」按上游厂商多选模型 → 测试保存；如需操作屏幕或执行 ADB 级命令，可在「设置 → 权限」启用无障碍或授权 Shizuku。

## 界面与交互

- **双主题与细致外观**：可在「默认（Material 3）」与「**MIUIX**」（超椭圆卡片、原生顶栏/滑杆/弹窗、弹性过卷与 Android 13+ 可选玻璃模糊）间切换，独立配置深浅模式、「JAgent 配色（默认）/ MIUIX 默认 / 跟随壁纸」配色方案、字体（JAgent Serif / 系统字体）、字号、圆角、气泡宽度、打字机速度与自动化边缘光。
- **全站高刷与稳定性调度**：全站交互容器与弹层标注 `preferredFrameRate(FrameRateCategory.High)`，长列表统一启用 `DefaultListCacheWindow` 预取与 Edge-to-Edge `contentPadding` 手势条避让；思考块/工具条展开收起锚定顶边不跳动，切换会话恢复阅读位置并做 `180ms` 原地淡入。
- **主壳与入口**：
  - **左侧抽屉**：带 `76.dp` AGSL 双指数阴影与 120Hz 手势跟踪，管理置顶/普通会话（改名、置顶、归档、拖动排序、导出 JSON、删除；默认加载最近 12 轮并支持按需加载更早轮次），底部直达「助手 / 定时任务 / 文件 / 悬浮窗控制台 / 设置」。
  - **对话页**：空态提供品牌标识与快捷提示词；顶栏右上角提供「内置浏览器 / 查看子智能体 / 打开终端」入口；输入栏内置「模型胶囊」（当前模型、按会话独立记忆的思考强度滑杆，以及按端点和厂商分组带品牌徽标的模型选择器）、上下文用量环、图片/文件附件、语音转写按钮与 `/` 工具及 `/goal` 指令联想。

## 核心能力

- **流式对话与多模态**：正文、思考过程与工具调用三路分段流式输出，支持增量 Markdown 渲染（表格、嵌套列表、代码块、可点击路径与直链/Base64 缩放图片）与节流打字机；支持随时停止、排队/立即插话、原地编辑消息与重答候选分叉（`‹ 1/2 ›`）、右侧轮次导航条、`/goal` 持续目标、待办清单栏、后台前台服务保活与对话完成通知，以及自研 WAV 录音转写和系统 TTS 朗读。
- **模型兼容与上下文控制**：兼容 **OpenAI `/chat/completions`**、**Anthropic `/v1/messages`** 与 **OpenAI `/responses`** 协议；支持多提供方切换、按模型覆盖上下文窗口与最大输出、阈值自动压缩或通过输入栏「+」/ `compress_context` 手动压缩、网络超时/5xx/429 自动重试（遵循 `Retry-After`），以及仅限局域网/本机地址生效的自签名证书放行。
- **四档能力与自动化**：能力按「标准 → 无障碍（读屏、API 30+ 截图、点击/滑动/输入，支持顶部状态条与边缘光）→ Shizuku（ADB 级 Shell）→ Root」叠加，可显式锁定最高执行档且绝不静默提权，探测状态缓存避免冷启动重复弹窗；内置**独立虚拟屏**（`ui_virtual_screen` + 可触控预览浮窗）与运行时**悬浮窗控制台**。
- **子智能体（Subagent）**：主流程可派生并管理独立子智能体（`spawn_agent` / `wait_agents` / `list_agents` / `cancel_agent`），在「设置 → 子任务」预设模板以约束助手、模型、工具白名单、审批策略、最大轮次与超时，并支持从对话内实时查看运行过程与审批响应。
- **交互式终端、可选 Linux 与实验性 SSH**：支持最多 4 个并发终端会话（Rust PTY 与 VT/ANSI 状态机），随包分发四 ABI GNU Bash `5.3.20` 与 ARM64 BusyBox `1.38.0`；ARM64 设备可在终端页按 SHA-256 校验安装 Alpine `3.22.2` 或 Debian `12`（PRoot），并将应用工作区挂载至 `/workspace`。另在「设置 → SSH 远程连接」与终端新建会话入口提供**实验性 SSH**（密码/私钥 Keystore 加密存储 + TOFU 指纹校验，支持交互式 SSH 终端与默认强审批的 `ssh_list_hosts` / `ssh_exec` Agent 工具）。
- **扩展系统与执行安全**：在设置页独立设置 **「插件与技能」** 双页签（**插件**支持本地 `.zip`/`.sapkg` 与 HTTP(S) 链接安装、覆盖更新保留加密 `env`、应用内新建 HTTP/Shell 模板、工具一键试跑、剥离密钥的安全导出与运行日志查看，涵盖 `http`/`shell` 工具、`tools/pre-execute` 钩子与上下文注入；**技能（Skill）**位于 `files/skills/`，提示词仅放摘要、运行时按需 `skill_read`），并在 **「工具与 MCP」** 中集中浏览内置/插件工具及管理 MCP 服务器（`stdio` / `http` 传输，命名 `mcp__服务名__工具名`）。工具调用配备「自动运行 / 每次询问 / 禁止」三档审批、`RunLedger` 重复调用提醒、`settings_put` 写后读回核验与敏感输入落盘脱敏。

## 内置工具速览

| 分组 | 工具 |
| --- | --- |
| 系统 | `device_info` `list_apps` `open_app` `open_url` `clipboard_read` `clipboard_write` `memory_write` `memory_read` `profile_write` `profile_read` |
| 文件 | `read_file` `write_file` `edit_file` `deliver_file` `list_dir` `find_files` `grep_files` |
| 界面与虚拟屏 | `ui_dump` `ui_screenshot` `ui_tap` `ui_long_press` `ui_swipe` `ui_click_text` `ui_type` `ui_type_into` `ui_key` `ui_current_app` `ui_wait` `ui_virtual_screen` |
| Shell 与终端 | `bash` `run_shell` `app_action` `settings_get` `settings_put` `terminal_open` `terminal_list` `terminal_read` `terminal_write` `terminal_interrupt` `terminal_close` |
| SSH（实验性） | `ssh_list_hosts` `ssh_exec` |
| 网络与浏览器 | `web_fetch` `web_download` `web_search` `browser_open` |
| 任务、目标与定时 | `todo_write` `todo_read` `goal` `goal_read` `goal_resume` `goal_update` `job_start` `job_list` `job_output` `job_kill` `schedule_create` `schedule_list` `schedule_update` `schedule_delete` |
| 技能、语音与助手 | `skill_list` `skill_read` `skill_save` `skill_download` `speak` `stop_speaking` `create_assistant` `get_session_status` |
| 引擎虚拟与子任务 | `compress_context` `ask_user` `spawn_agent` `wait_agents` `list_agents` `cancel_agent` |

另动态挂载启用中的 MCP 工具（`mcp__服务名__工具名`）与插件工具（`<插件id>_<工具名>`）。

## 原生内核与目录结构

CMake 3.22.1 为四种 ABI 编译同一份启用 `lto = "fat"` 的 Rust 静态库，并连同 C++ JNI 桥接与终端内核合并链接为单一 **`libsuixing_search.so`**（16 KB 页对齐），承载文件搜索/编辑/观测、用量只读投影与聚合、SSE 与接口载荷解析、JSON 编解码、Markdown 解析、会话 JSONL 与转录分组、上下文预算与压缩规划、Skill/列表顺序、参数脱敏与插件校验、无障碍 XML/HTML 正文提取、SHA-256、抽屉手势状态机及 Android PTY/VT 仿真；所有权限判断、文件写入与异常回退均由 Kotlin 兜底。

```
app/src/main/java/com/suixing/agent/
├── MainActivity.kt / SuixingApplication.kt   入口（edge-to-edge、外观快照、ReportDrawnAfter）
├── core/            全局单例 Core（lazy 子系统初始化）、JSON 流式编码、原子读写与原生桥接
├── data/            DataStore 设置、meta + JSONL 会话存储、OffsetCache、Keystore 凭据、记忆/用量/性能
├── capability/      能力探测与执行（标准 / 无障碍 / Shizuku / Root / 所有文件访问）
├── service/         无障碍服务、前台保活、悬浮窗控制台、自动化状态与边缘光、定时提醒、终端保活
├── tools/           ToolRegistry 与各内置工具包
├── mcp/             MCP 客户端（stdio / HTTP / SSE 与重连管理）
├── plugins/         插件清单校验、沙箱环境配置与工具/钩子/上下文运行时
├── skills/          SkillStore 扫描、frontmatter 解析与导入管理
├── voice/           AudioRecord WAV 录音转写与系统 TTS
├── llm/             OpenAI / Anthropic / Responses 流式客户端、SSE 解析与报错映射
├── agent/           AgentEngine 主循环、审批闸门、压缩裁剪、RunLedger 与子智能体池
├── terminal/        多会话终端调度、远程传输桥接与 Termux 视口适配
├── ssh/             实验性 SSH 主机加密存储（SecretBox）与 JSch 客户端引擎
├── virtualscreen/   独立虚拟屏与预览窗口控制
└── ui/
    ├── SuixingApp.kt / PageMotion.kt   主壳导航、状态交接与 120Hz 路由动画
    ├── theme/        Material 3 与 MIUIX 主题桥接、字体与动态色板
    ├── components/   基础控件、Miuix 适配、ProviderBrand 品牌矢量、AppIcons 与 Markdown 渲染
    ├── drawer/       抽屉会话列表、AGSL 阴影、手势与排序持久化
    ├── chat/         对话列表、流式增量与打字机、折叠块、输入栏与模型选择器
    ├── onboarding/   六步首次引导（欢迎 / 外观 / 服务 / 模型 / 权限 / 完成）与预置模板
    ├── assistant/    助手半屏列表、头像裁剪与编辑器
    ├── browser/      内置 WebView 浏览器与本地 HTML 浏览
    ├── terminal/     交互式终端页面与 Linux 环境安装引导
    ├── automation/   UI 自动化控制（虚拟屏、边缘光与状态条）
    ├── capability/   权限与四档能力管理页
    ├── extension/    记忆与技能管理页
    ├── files/        工作区、/sdcard 与插件只读文件浏览器
    ├── schedules/    定时提醒管理页
    ├── tasks/        后台任务与待办页面
    └── settings/     设置主页、模型/对话/子任务/外观/插件与技能/工具与 MCP/SSH/网络语音/数据/存储/用量/性能/会话与关于页
```

## 构建、测试与签名

1. **工具链准备**：JDK `17`、Android SDK（`platforms;android-37.2`、`build-tools;37.0.0`、`ndk;28.2.13676358`、`cmake;3.22.1`，并在 `local.properties` 指定 `sdk.dir`），以及固定 Rust `1.100.0` 工具链与离线依赖：
   ```bash
   rustup toolchain install 1.100.0 --profile minimal
   rustup target add --toolchain 1.100.0 aarch64-linux-android armv7-linux-androideabi x86_64-linux-android i686-linux-android
   cargo +1.100.0 fetch --locked --manifest-path app/src/main/rust/suixing-search/Cargo.toml
   ```
2. **测试与出包**（使用仓库 Gradle Wrapper `9.9.4`；仅构建和测试 **Release** 变体，Debug 会追加 `.debug` 包名后缀且不代表 R8 真实性能）：
   ```bash
   # Rust 终端仿真单元测试
   cargo +1.100.0 test --release --locked --offline --manifest-path app/src/main/rust/suixing-search/Cargo.toml terminal::tests

   # Release JVM 单元测试（报告见 app/build/reports/tests/testReleaseUnitTest/index.html）
   ./gradlew :app:testReleaseUnitTest

   # 构建 Release APK（加 -PrustAbi=arm64-v8a 可只打单架构包）
   ./gradlew :app:assembleRelease
   ```
3. **签名与 CI**：Release 默认开启 R8 混淆与资源收缩（`proguard-rules.pro`），并使用仓库内置的 `app/sideload.keystore`（alias/密码 `lingshu`）自签以保留侧载覆盖升级兼容性（请勿更换 keystore）；`.github/workflows/android.yml` 在 `main` 推送与 PR 时自动执行 Rust 终端测试、Release 单元测试、脚本 fixture 检查并构建上传 Release APK。

## 已知限制

- 无障碍截图需要 Android 11（API 30）及以上。
- 部分国产 ROM 默认限制第三方应用的无障碍权限，需在系统设置中手动放行。
- Android 16+ 若开启「高级保护模式」，可能会拦截未知来源安装包或限制无障碍服务。
- 设备重启后，Shizuku 需重新通过无线调试或 Root 激活。
- `stdio` 模式 MCP 服务以本应用权限运行，无法直接访问 Termux 私有目录（推荐在 Termux 中使用 `http` 模式）。

## 许可与致谢

- 本项目自有代码采用 **MIT + NO CLAUDE License (MITNC-1.0)**（`LicenseRef-MITNC-1.0`，Source-Available）发布，见 [LICENSE](LICENSE)。
- 随 APK 分发的 GNU Bash、BusyBox、PRoot、Rust 标准库及锁定 crate、Termux 终端组件等各自适用原开源许可，完整清单与校验来源见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- 图标资源来自 [Lucide](https://lucide.dev)（ISC）与 [lobe-icons](https://github.com/lobehub/lobe-icons)（MIT）。
- 功能交互与视觉设计致谢 [Operit](https://github.com/AAswordman/Operit) 与 [Aether 扶摇](https://github.com/Zhou-Shilin/Aether)（独立实现，未复制源码）。
- 维护与协作贡献见 [GitHub Contributors](https://github.com/zeng6125-rgb/suixing/graphs/contributors)。
