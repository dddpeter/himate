# HiMate · Personal Agent

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)

基于 Spring Boot 3.4 + LangChain4j 1.18 的个人智能体（Personal Agent）：意图路由 + 流式对话、文档问答、联网调研、图片/PPT 生成、OpenViking 共享记忆。前端 React 18 + Vite，SSE 实时推送。

本项目基于 [MIT License](./LICENSE) 开源。

## 核心功能

| 能力 | 说明 | 依赖 |
|---|---|---|
| 流式对话 | SSE 逐 token 输出，意图路由自动分发 | 任意 OpenAI 兼容 / Anthropic 协议凭证（`llm.api-key`） |
| 意图分类 | LLM 语义判定为主（含多轮调图上下文融合），规则只做结构图/文件操作否决与分类器故障兜底 | 无 |
| 文档问答 | 上传 .pdf/.docx/.pptx/.txt，基于文档内容问答，支持多轮追问 | 无 |
| 联网调研 | SearXNG/Tavily 双引擎搜索（设置界面运行时切换，去重/截断/缓存）+ 每会话搜索硬预算，输出带来源链接的结构化报告 | SearXNG 或 Tavily（可选） |
| 网页抓取 | web_fetch 工具：HTTP 直抓 + Jina Reader 降级转 Markdown；SSRF 防护（含重定向逐跳校验）、会话预算、缓存、截断 | 默认开启（设置 → 联网） |
| 图片生成 | 多 Provider 实例（设置 → 媒体增删改/启停/默认/在线测试，保存即时生效），SenseNova 文生图 b64/URL 双模式，产物本地化 | 首启由 env/yml 迁入 SQLite，之后界面为准 |
| PPT 生成 | LLM 大纲（防御式解析 + 数量钳制）+ Apache POI 渲染 .pptx | 无（本地） |
| 共享记忆 | OpenViking 语义召回/保存，跨会话团队记忆 | OpenViking（可选） |
| 技能启停 | 目录式技能逐项启用/禁用 + 重新扫描；禁用不进入提示与工具 | 无 |
| MCP 管理 | mcp.json 热重载、粘贴导入/启停/删除、可用性指示与工具清单；配置文件损坏（非法 JSON / 顶层非对象）时拒绝写入并保留原文件 | MCP 服务（可选） |
| Hooks 策略闸 | Claude Code 兼容 `hooks.json`（用户级 `~/.himate` + 项目级 `.himate/`，热重载）：5 事件（SessionStart/UserPromptSubmit/PreToolUse/PostToolUse/Stop）子进程执行；deny 拦截工具调用、ask 弹确认卡、additionalContext 注入对话上下文；配置损坏降级为 0 hook 不阻断启动；`updatedInput` 改写生效（`himate.hooks.rewrite-enabled` 默认关闭：关闭=解析+告警，开启=仅内置 shell 家族工具按改写后参数执行，模型历史/SSE 工具卡同步生效参数）；`/hooks/test` 单事件干跑；设置 → Hooks 面板提供状态回读/热重载/干跑 | 无（未配置零开销直通） |
| Skill 管理 | 启停、重扫、.zip/SKILL.md 上传安装（覆盖安装先拷贝再原子替换，失败不丢旧版）、附带文件按需读取（.env / *.pem / *.key 等密钥类文件拒绝读取） | — |
| 本地命令 | 三层安全门（总闸/模式/危险判定）+ 危险命令人工确认 + 执行历史；危险判定按破坏范围分档（2026-12-26）：FATAL（`rm -rf /`、格式化、覆盖块设备等根/整盘/家目录级破坏）**直接硬拒不提供放行通道**，GUARDED（关机/账户变更/注册表等）弹确认浮卡由用户拍板（多条待确认时胶囊切换，回执即消失），未确认 60 秒自动拒绝；删除族/chmod/find 按目标路径判级，清 build 目录、`sudo systemctl restart` 等日常操作不再误弹卡；解析不清的命令退回旧黑名单口径弹卡；`fatal-patterns` 自定义硬拒规则、`fatal-hard-block=false` 调试逃生阀；ssh 远端载荷不参与本机判定；Windows shell 可选（默认 auto：bash → PowerShell → cmd 探测，WSL bash 排除；设置 → 本地工具可切）；**单次执行上限运行时可配**（设置 → 本地工具，1~3600 秒，默认 120），且工具调用的等待上限恒 ≥ 该值——长任务不会在跑完前被掐断，超时强杀时连子进程一并清理不留孤儿 | 需 `agent.shell.allowed=true` |
| 文件操作 | `read_file` / `write_file` / `edit_file` / `list_dir` / `grep` 内置工具，不经 shell、无需转义；限定在允许目录内（悬空符号链接拒绝写入，grep 跳过符号链接文件）；覆盖/修改前须先读；单次读/改 ≤8MB；read_file 默认分段（600 行/次，可用 start_line 续读）；grep 带深度限制与 10 秒正则超时；只有敏感文件（密钥、构建清单、可执行脚本等）写入才弹确认，确认按会话推送给发起会话的窗口 | 与本地命令共用总闸与允许目录 |
| Git 工程 | `gitStatus` / `gitDiff` / `gitLog` / `gitStage` / `gitCommit` / `gitPush` 六个工具，直接调 git 可执行文件（不经 shell，免转义与注入面）；仓库用 `rev-parse --show-toplevel` 定位、路径限定在允许目录内；`gitCommit` 传 paths 时走**隔离索引**只提这些路径、全程不碰用户真实暂存区（他人 staged 内容逐字节保留），不传 paths 才提交整个暂存区；敏感文件（`.env*`、密钥、证书）与二进制拒绝提交；提交前按资产性质分档体检（2026-12-29，判定在 `BinaryGuard`，通道 A/B 与面板同口径）：图片/文档/字体等数据资产按 10MB 上限放行（PNG/ICO/WOFF2 含 NUL 不再误判），exe/so/class/jar/bin 等可执行物一律硬拒，未知扩展名回退 NUL 嗅探，任一路径命中即整次拒绝；`gitStage` 会预告哪些文件提交时会被拦；`gitStage`/`gitCommit` 按仓库加锁防并发污染；commit/push 均免确认（2026-12-25 定案，与 Git 面板「按钮即确认闸」同口径），首次推送自动设 upstream、超时上限 300 秒；不接受 `--force`/`--hard`/`--amend` 等破坏性参数（不进参数面） | 与本地命令共用总闸与允许目录 |
| 会话管理 | 多会话切换/删除（SQLite 收口 + localStorage 双轨）；记忆增量折叠（旧轮次摘要成折叠块累积，每次只折上次折叠后新增的原文，单次摘要输入恒小；被折原文归档检查点、模型可回溯）；会话级并发互斥；StreamHub 多窗口同步观看 | 无 |
| 右侧面板（dock） | 聊天右侧一块面板三种视图：文件预览（多标签 keep-alive，切视图不丢滚动位置）、Git（工作区/暂存/diff/提交历史 + 自动生成提交信息 + 提交并推送，窄栏为紧凑形态、可展开到整页）、话题轨迹（会话主题时间轴 + 记忆压缩记录，可定位回某一轮）。视图切换段与文件标签条分开——文件是内容实例、Git/话题是工具视图，不混在同一条标签里；顶栏 Git 与话题图标直接切到对应视图，`#/git` 旧直链等价于打开 Git 视图 | 无 |
| 模型档案 | 多模型管理：提供商（凭证收归）+ 模型档案按提供商分组（设置增删改即时生效，连通性测试与端点发现，导入自动归组） | SQLite（内置） |
| 用户记忆 | 本机用户画像与长期记忆（~/.himate/USER.md、MEMORY.md），跨会话延续 | 无 |
| 项目上下文 | 会话归属带工作目录的项目时，自动读取项目主目录下的约定文档（AGENTS.md / CLAUDE.md / GEMINI.md / .cursorrules / .windsurfrules / .github/copilot-instructions.md / README.md）注入 system message；单文件 ≤8K 字符、整段 ≤20K、内容相同去重，文件改动即时生效。**仓库信任门**：项目设置里可关闭信任，此后约定文件（README 除外）、项目记忆与教训不再注入，README 仅作参考；默认信任，存量项目零感知 | 无 |
| Agent Skills | 目录式技能（SKILL.md），清单注入 system message，模型按需读取正文 | 技能目录（可选） |
| 快捷键 | 全局与应用级键盘操作：`Ctrl/⌘+N` 新会话、`Ctrl/⌘+K` 搜会话、`Ctrl/⌘+[` `]` 前后切换会话、`Ctrl/⌘+.` 停止生成、`Ctrl/⌘+↓` 跳到底部、`Ctrl/⌘+1/2/3` 切视图、`Ctrl/⌘+B` 收放侧栏、`Ctrl/⌘+/` 快捷键一览；输入框内 `Ctrl+Z` 撤销（含提示词填入/清空等程序化改动，自维护历史，突破受控组件清空原生撤销栈的限制）、`Ctrl+Shift+Z` / `Ctrl+Y` 重做、`Ctrl+U` 清空、`Ctrl+Enter` 发送 | 无 |
| 提示词模板 | 聊天空状态模板卡片 + 输入框工具栏选择器（31 个内置：编码工作流 + 调研/文档/PPT 等助手场景），点击填入/直接发送；自定义、覆盖、隐藏内置，存 `~/.himate/prompt-templates.json` | 无 |
| 可观测 | 意图遥测（分类分布/兜底率/延迟）、决策链 trace 日志、深度健康自检 | 无 |
| MCP 工具 | MCP Server 工具接入（StreamableHTTP，fail-fast 工具清单断言） | MCP 服务（可选） |

## 快速开始

### 0. 环境要求

- JDK 21（注意：JDK 25 与本项目 Lombok 注解处理器不兼容，必须用 21 编译）
- Maven 3.9+、Node.js 18+

### 1. 后端（backend/）

```bash
cd backend
cp ../.env.example .env   # 按需填写后 source 或逐项 export

# 模型接入（三选一，优先级：通用模式 > HQAI > demo 端点）
# 方式一：OpenAI 兼容协议（OpenAI / DeepSeek / Kimi / vLLM / OneAPI / 硅基流动等）
export LLM_PROVIDER=openai            # 默认值，可省略
export LLM_API_KEY=<你的key>
export LLM_MODEL=deepseek-chat        # 必填
export LLM_BASE_URL=https://api.deepseek.com   # 可选，留空用 OpenAI 官方

# 方式二：Anthropic 协议（Claude / Anthropic 兼容网关）
# export LLM_PROVIDER=anthropic
# export LLM_API_KEY=<你的key>
# export LLM_MODEL=claude-sonnet-4-5   # 必填；LLM_BASE_URL 留空用官方

# 方式三：HQAI 网关（公司内网，X-API-Key/X-Secret-Key 鉴权）
# export HQAI_KEY_ID=<你的应用KeyId>
# export HQAI_SECRET_KEY=<你的SecretKey>

# 可选：联网调研 / 图片生成 / 共享记忆（仅首次默认值，之后在设置界面改）
export SEARXNG_BASE_URL=http://<searxng-host>:8080
export SENSENOVA_API_KEY=<你的key>
export OPENVIKING_ENABLED=true
export OPENVIKING_BASE_URL=http://localhost:1933

mvn spring-boot:run
# 默认 8080
# GET /api/health               存活探测（免认证，供外部监控/探活）
# GET /api/v1/himate/health       简单健康检查
# GET /api/v1/himate/health/deep  依赖自检（LLM/SearXNG/OpenViking/MCP 分项状态）
# GET /api/v1/himate/metrics      意图遥测快照
```

### 2. 前端（frontend/）

```bash
cd frontend
npm install
npm run dev   # http://localhost:5173，Vite 已代理 /api → 8080
```

前端 = React 18 + TypeScript + Vite 5 + **SCSS**（样式一律 `.scss`，非 CSS Modules）：全局主题令牌在 `src/index.scss`（10 套主题的 CSS 变量），组件样式只引用令牌、不硬编码颜色。

### 3. SearXNG（可选，docker compose）

```yaml
services:
  searxng:
    image: searxng/searxng:latest
    ports: ["8080:8080"]
    environment:
      - SEARXNG_BASE_URL=http://localhost:8080
    volumes:
      - ./searxng:/etc/searxng
```

`settings.yml` 需启用 JSON 格式：`search.formats: [html, json]`。

### 4. 桌面版安装包（推荐分发形态，Windows / macOS / Linux）

桌面版 = Electron 壳 + 内置 JRE 的单体应用，装完双击图标即用，目标机器**无需 JDK/Node**；数据布局沿用 `~/.himate`（可用 desktop.env 指向既有数据目录），会话/设置/记忆随库保留。**桌面版是唯一分发形态**（jar+bat 与 Tauri 打包链路均已退役；已有旧安装可按下方「共存」条目迁移）。

**获取安装包**：v1 不走 Release 自动化，在仓库 Actions 页手动触发——「Desktop Build」→ Run workflow → 三平台矩阵构建完成后，在该次运行页底部 Artifacts 下载：

| Artifact | 内含产物 | 安装方式 |
|---|---|---|
| `himate-desktop-windows-latest` | `HiMate_0.2.95_x64_en-US.msi` | 双击安装。**未签名**：SmartScreen 弹窗时点「更多信息 → 仍要运行」 |
| `himate-desktop-macos-latest` | `HiMate_0.2.95_aarch64.dmg` | 挂载后拖入 Applications（Apple Silicon，Intel Mac v1 未覆盖）。**未签名**：首启右键 →「打开」，或终端 `xattr -cr /Applications/HiMate.app` |
| `himate-desktop-ubuntu-22.04` | `himate_0.2.95_amd64.deb` 与 `himate_0.2.95_amd64.AppImage` | deb：`sudo apt install ./himate_*.deb`（apt 解析依赖；裸 `dpkg -i` 缺 webkit 依赖会报错）；AppImage：`chmod +x` 后直接运行，报 FUSE 错误时 `sudo apt install libfuse2` |

运行要点：

- 后端监听 `18089` 起的端口（被其他程序占用时壳顺延探测 18089+N，首个可用即用；段内全占启动失败并弹系统通知），默认仅绑 `127.0.0.1` 且叠加回环来源过滤（`LocalOnlyFilter` + 回环绑定双层锁）；「设置 → 运行环境 · 服务监听」可切换为允许局域网访问（绑定 `0.0.0.0`，重启生效，为 A2A 协作 / metric 采集等外部集成预留）；**点 X/Alt+F4 最小化到系统托盘**，后端在后台继续运行（首次隐藏弹一条系统通知提示），托盘左键单击回到窗口，右键菜单「显示 / 退出 HiMate」——退出才会真正停掉后端
- 启动画面轮询 `/runtime/ready`（120s 超时）；后端秒退自动重试一次（安装后首次运行可能被杀软全量扫描打断），仍失败则带退出码报错
- 日志：sidecar 启动命令与应用日志都在 `~/.himate/logs/` 与安装目录 `logs/` 下（`desktop-sidecar.log` / `himate.log`，后者 20MB×14 天轮转）
- **与旧 jar+bat 安装共存、共用数据**：MSI 可装进既有安装目录（静默装：`msiexec /i HiMate_0.2.95_x64_en-US.msi INSTALLDIR=D:\apps\himate`，或安装向导改目录）；在安装目录 `resources\desktop.env` 写 `HIMATE_DB_PATH=D:/apps/himate/data/db/himate.db` 等条目（对位旧 config.bat，见 ARCHITECTURE 2.1）即可指回原数据目录，会话/设置/记忆零迁移。**同一数据库不要两实例同时写**——若仍在用旧安装的 start.bat 实例，切桌面版前先停掉它
- 卸载走系统正常流程，`~/.himate` 数据目录保留不动

本机开发与打包前置（rustup + MSVC、国内镜像、`cargo run`）见 ARCHITECTURE 2.1；桌面化决策与边界见 `docs/plans/2026-12-05-PLAN-DESKTOP.md`。

## API 一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/health` | 存活探测（免认证，供外部监控/探活脚本；深度自检仍需 token） |
| GET | `/api/v1/himate/health` | 简单健康检查 |
| GET | `/api/v1/himate/health/deep` | 深度自检（各依赖独立探活，2s 超时） |
| GET | `/api/v1/himate/metrics` | 意图遥测（分布/兜底率/解析失败率/延迟） |
| POST | `/api/v1/himate/chat` | 同步聊天 |
| POST | `/api/v1/himate/chat/stream` | 流式聊天（SSE） |
| POST | `/api/v1/himate/upload` | 文件上传（白名单 .pdf/.docx/.pptx/.txt） |
| DELETE | `/api/v1/himate/sessions/{id}` | 删除会话（记忆文件+预算计数+SQLite 行级联清理） |
| GET/PUT | `/api/v1/himate/sessions` | 会话列表读取/覆盖（前端双轨同步） |
| GET/PUT | `/api/v1/himate/sessions/{id}/messages` | 会话消息读取/覆盖 |
| POST | `/api/v1/himate/sessions/{id}/compact` | 手动触发会话记忆压缩（绕过自动阈值/冷却；会话生成中拒绝，返回 `{ok, outcome}`：compacted/nothing_to_compact/busy/failed） |
| POST | `/api/v1/himate/chat/stream/join` | 观看窗口接入活跃会话流（SSE） |
| POST | `/api/v1/himate/chat/stream/cancel` | 取消会话正在运行的流（停止按钮：脱离订阅；底层生成继续至自然结束，锁由收尾器释放，幂等） |
| POST | `/api/v1/himate/chat/interject` | 生成中插话（不打断）：注入活跃流每轮请求尾部，模型从下一轮看到；无活跃流返回 NO_ACTIVE_STREAM；仅发起端（X-Client-Id 匹配 owner）可插话，观看端返回 NOT_OWNER，队列达 16 条返回 TOO_MANY |
| GET | `/api/v1/himate/chat/streams/active` | 活跃流列表（多窗口自动接入；含 ownerId 供观看端判定输入排队） |
| GET/PUT | `/api/v1/himate/config/{key}` | app_config KV 读写 |
| GET/POST | `/api/v1/himate/model-profiles` | 模型档案列表（含提供商）/新增 |
| DELETE | `/api/v1/himate/model-profiles/{id}` | 删除模型档案 |
| POST | `/api/v1/himate/model-profiles/test` | 模型档案连通性测试 |
| GET/POST | `/api/v1/himate/model-providers-groups` | 模型提供商列表/新增更新 |
| DELETE | `/api/v1/himate/model-providers-groups/{id}` | 删除提供商（挂有模型时拒绝） |
| POST | `/api/v1/himate/model-catalog/discover` | 端点发现（导入向导） |
| GET/PUT | `/api/v1/himate/memory/user-profile` | 用户画像（USER.md）读写，8KB 钳制 |
| GET/PUT | `/api/v1/himate/memory/longterm` | 长期记忆（MEMORY.md）读写，16KB 钳制 |
| GET/PUT | `/api/v1/himate/memory/shared/config` | 共享记忆连接配置（开关/地址/密钥/前缀/条数）；配置落 SQLite，保存即生效；apiKey 只回显 hasApiKey |
| POST | `/api/v1/himate/memory/shared/config/test` | 只验证连通性不保存（界面「测试连接」） |
| GET | `/api/v1/himate/skills` | 已安装技能列表（含启用状态） |
| GET | `/api/v1/himate/runtime` | 运行环境快照（Java/OS/库/记忆/上传/日志/技能/MCP 路径） |
| GET | `/api/v1/himate/runtime/ready` | 就绪探测（桌面壳启动轮询：ready/版本/端口/进程号，轻量不遍历文件系统） |
| GET | `/api/v1/himate/runtime/logs` | 日志目录状态（当前目录/来源/默认目录） |
| PUT | `/api/v1/himate/runtime/logs/dir` | 切换日志输出目录（空字符串=恢复默认，即时生效） |
| PUT | `/api/v1/himate/skills/{name}` | 启用/禁用技能（落 SQLite） |
| POST | `/api/v1/himate/skills/rescan` | 重新扫描技能目录 |
| POST | `/api/v1/himate/skills/install` | 上传安装技能（.zip 或 SKILL.md，`overwrite=true` 覆盖） |
| GET | `/api/v1/himate/mcp` | MCP server 列表（连接状态/工具清单/来源） |
| POST | `/api/v1/himate/mcp/reload` | 热重载 mcp.json（免重启） |
| POST | `/api/v1/himate/mcp/import` | 粘贴批量导入 mcp.json（`dryRun` 预览；stdio 条目跳过并给原因） |
| GET | `/api/v1/himate/hooks` | hook 状态总览（计数/配置路径/两级配置原文/lastError） |
| POST | `/api/v1/himate/hooks/reload` | 热重载 hooks.json（免重启） |
| POST | `/api/v1/himate/hooks/test` | 单事件干跑（真实执行命中的 hook 命令，返回合并决策） |
| PUT | `/api/v1/himate/mcp/servers/{name}/enabled` | 启用/禁用 server（写 enabled 并重载，返回真实连接状态） |
| DELETE | `/api/v1/himate/mcp/servers/{name}?target=user\|project` | 从指定层级配置删除 server |
| GET | `/api/v1/himate/tools/shell` | 本地命令状态（总闸/模式/允许目录/默认工作目录/待确认） |
| PUT | `/api/v1/himate/tools/shell/enabled` | 开关总闸（SQLite，即时生效，无需重启） |
| PUT | `/api/v1/himate/tools/shell/dirs` | 整体替换允许工作目录（默认 `~/.himate` + 用户目录，路径须已存在） |
| PUT | `/api/v1/himate/tools/shell/mode` | 切换模式 off/auto |
| PUT | `/api/v1/himate/tools/shell/shell` | 切换 Windows shell：auto/bash/powershell/cmd/自定义路径（SQLite，下一轮命令生效） |
| PUT | `/api/v1/himate/tools/shell/max-timeout-seconds` | 修改单次执行上限秒数（1~3600，SQLite，下一轮命令生效；工具调用等待上限随之联动） |
| POST | `/api/v1/himate/tools/shell/{confirmId}` | 危险命令/敏感写入确认回执（放行/拒绝） |
| GET | `/api/v1/himate/tools/shell/history` | 本地命令执行历史 |
| GET | `/api/v1/himate/memories` | 共享记忆检索代理（OpenViking，query 为空只查启用状态；开关走配置非启动期） |
| DELETE | `/api/v1/himate/memories?uri=` | 删除共享记忆（契约未实测，失败降级只读） |

SSE 事件：`text` / `tool_call`（含 `round` 轮次）/ `tool_result`（含 `durationMs` 耗时）/ `thinking`（原生思考流）/ `round`（agent 循环第 N 轮 LLM 调用）/ `round_stat`（每轮 token/耗时小计）/ `progress`（搜索/抓取预算进度）/ `media` / `skill`（用户指定技能强制注入）/ `error`（含类型化 code：SESSION_BUSY、FILE_PARSE、UPSTREAM_FAIL、INTERNAL）/ `done`。done 前的 `usage` 事件携带 token 用量、`rounds`（权威轮数）与 `durationMs`（总耗时）。多端会话：`interjected`（插话受理广播，所有订阅端渲染插话气泡）。所有请求头 `X-Client-Id`（浏览器实例 uuid，axios interceptor + SSE fetch 手动注入）标识发起端身份。

生成中插话：`POST /chat/interject`——不打断当前回复，把用户补充指示注入活跃流（每轮请求携带，`ChatRequest` transformer 追加），模型从下一轮看到；无进行中的流返回 `NO_ACTIVE_STREAM`（前端回退普通发送）。

## 生产级设计要点

改造依据《Hello-Agents》教程（Datawhale）全 16 章的生产级工程原则，详见 [2026-12-04-PLAN-PRODUCTION.md](./docs/plans/2026-12-04-PLAN-PRODUCTION.md)：

- **循环硬终止**：研究链路搜索调用按会话计数（默认 8 次，`agent.research.max-searches` 可配），超预算返回降级提示强制 LLM 收敛
- **防御式解析**：所有 LLM JSON 输出（意图分类、PPT 大纲）走统一解析器——围栏剥离/平衡块抽取/尾逗号与中文引号规范化多级回退，字段长度钳制
- **搜索治理**：结果 URL 去重、snippet 截断（1200 字符）、查询缓存（5 分钟 TTL）
- **会话互斥**：同一会话并发请求立即返回 SESSION_BUSY，finally 释放锁
- **温度分档**：对话 0.5 / 研究·文档 0.2 / 分类 0.0（贪心），`hqai.profiles.*` 配置化
- **深度健康自检**：SearXNG/OpenViking/MCP 分项探活，MCP 连接成功但工具清单为空即报异常（fail-fast）
- **可观测**：意图分布、LLM 兜底/解析失败/调用失败计数、分类耗时聚合；意图判定与媒体生成决策链 trace 日志

## 配置参考（application.yml）

| 键 | 默认 | 说明 |
|---|---|---|
| `llm.provider` | openai | 通用模式协议：`openai`（OpenAI 兼容）/ `anthropic` |
| `llm.api-key` / `llm.model` | 空 | 通用模式凭证与模型名；api-key 配置后优先生效 |
| `llm.base-url` | 官方默认 | 自定义端点（vLLM/OneAPI/网关等） |
| `llm.max-tokens` | 4096 | Anthropic 协议必填参数上限 |
| `hqai.key-id` / `hqai.secret-key` | 空（环境变量注入） | HQAI 网关凭证（llm 未配置时的回退） |
| `hqai.llm.model-name` | kimi-k2.6 | 模型名 |
| `agent.profiles.chat/research/docqa/classify.temperature` | 0.5/0.2/0.2/0.0 | 各链路采样温度 |
| `agent.tool.chat-round-trips` | 100 | 聊天链路工具轮数预算（设置 → 运行环境可改 1-999，改后即重建 assistant；耗尽即结束本轮，进度保留，由用户决定是否手动「继续」） |
| `agent.tool.research-round-trips` | 200 | 研究链路工具轮数预算（多步调研需求更大） |
| `agent.tool.auto-resume` | false | 预算耗尽后是否自动补发「继续当前任务：<目标>」续跑（默认关闭，对齐 pi「停止=完成」：不无人值守地连烧多段；打开后前端最多续 20 段） |
| `agent.plan.auto-plan-first` | true | 复杂任务先规划后执行：按规则（明说要计划 / 多项列表 / 多个文件路径 / 带体量动作词的长需求等，零 LLM 调用）判定后进入规划阶段，写类工具暂不可用，模型调研后经 `submitPlan` 提交计划；计划末尾的 `- [ ]` 清单自动落成任务清单并进入执行阶段。琐碎任务不触发 |
| `agent.plan.require-approval` | false | 计划提交后是否需用户在确认卡上批准才执行（默认自动放行；写操作原有的确认卡不受影响） |
| `agent.plan.completion-gate` | true | 完成闸门：执行阶段的回合收尾时任务清单仍有未完成项则自动续跑一段，全部完成才算结束。只对走过计划的任务生效；条目内容改写为 `[受阻]` 开头或删除即视为已处置。与 `agent.tool.auto-resume` 相互独立 |
| `agent.plan.gate-max-continuations` | 5 | 每个任务完成闸门最多续跑的段数（0-20；0 = 只提示不续跑）。清单连续两段无进展也会停手并提示 |
| `agent.todo.max-in-progress` | 4 | 任务清单同时处于进行中的条目上限（1-16） |
| `agent.llm.transient-retries` | 4 | 流式请求遇限流 / 服务出错 / 断连时的原地重试次数（0-10；0 = 不重试直接报错）。等待时间逐次加倍（0.5/1/2/4 秒）并带一成抖动，重试期间界面显示提示 |
| `agent.llm.backoff-max-ms` | 30000 | 上述重试等待时间的上限（500-600000 毫秒） |
| `agent.memory.compact-threshold-tokens` | 24000 | 会话记忆折叠窗口压力门 token 阈值（未配模型窗口时的兜底；配了 contextWindow 的模型按窗口×0.6 动态取）。**触发水位只吃模型返回的真实用量**：每轮 HTTP 调用完成后把该轮 input+output token 注入为锚点，锚点越线才折叠（本地不做估算）。每次折叠只摘要 [上次折叠块之后， 保留区) 的新增原文，旧块不重压；锚点越过窗口×0.85 先触发占位降级——旧工具输出整批归档为占位提示，原文整段归档 SQLite 检查点，模型可经 recallHistory 工具回查，接口见 `GET /sessions/{id}/checkpoints`；provider 400 超窗由 markContextOverflow 强制折叠兜底 |
| `himate.llm.call-log` | true | 大模型调用日志（logger 名 `LLM_CALL`）：每次模型请求一行流水（档案/协议/模型/消息数/耗时/token 用量），失败记 WARN；`false` 关闭，或 `logging.level.LLM_CALL=OFF` 仅静默本监听（demo 档案与连通性测试不挂） |
| `himate.db.path` | ~/.himate/db/himate.db | SQLite 库文件路径（WAL） |
| `himate.memory-dir` | ~/.himate | 本机用户记忆目录（USER.md / MEMORY.md） |
| `skills.dirs` | ~/.agents/skills,~/.himate/skills | Agent Skills 扫描目录 |
| `skills.install-dir` | ~/.himate/skills | 上传安装技能的落盘目录（装完自动重扫） |
| `agent.research.max-searches` | 8 | 研究链路每会话搜索硬预算（首次默认值；设置 → 运行环境 · Agent 参数） |
| `agent.web.fetch.enabled` / `agent.web.fetch.jina-enabled` | true / true | 网页抓取总闸与 Jina Reader 降级（首次默认值，运行时以 SQLite 为准，设置 → 联网） |
| `agent.web.fetch.max-fetches` / `max-content-length` | 12 / 100000 | 每会话抓取硬预算 / 单次返回字符截断 |
| `agent.web.search.provider` | searxng | 搜索引擎：`searxng` / `tavily`（运行时可切，tavily 未配 key 自动回退） |
| `agent.web.search.tavily-api-key` | 空（`TAVILY_API_KEY`） | Tavily 凭证（也可在设置 → 联网 填写，只存本机不回显） |
| `searxng.base-url` / `language` / `max-results` / `enabled` | http://localhost:18080 / zh-CN / 8 / true | SearXNG 连接（首次默认值；设置 → 联网 · SearXNG 连接，下一轮搜索生效） |
| `media.providers.sensenova.*` | 空 | 媒体 provider 首启迁入 media_providers 表（之后设置 → 媒体 管理多实例，DB 唯一事实源） |
| `storage.local-path` | /data/files | 上传/生成文件根目录（会话元数据已迁 SQLite，用户记忆在 ~/.himate） |
| `openviking.enabled` | false | 共享记忆开关 |
| `openviking.base-url` | http://10.16.11.90:1933 | OpenViking 服务地址 |
| `openviking.search-limit` | 5 | 单次召回条数 |

## 测试

```bash
cd backend && mvn test   # 全量绿：解析器/预算守卫/记忆压缩/模型档案/SQLite 存取/Skills/MCP 配置/意图评测/媒体容错/网页抓取全链路(SSRF/GBK/降级)/搜索引擎路由等
```

## 飞书渠道（可选）

「设置 → 渠道」填入飞书自建应用的 appId/appSecret 即可启用：在飞书里和 HiMate 机器人 p2p 对话（支持图片/文件附件，**一条消息可带多个附件**，图文混排富文本里的内嵌图也能收到；落盘保留原始文件名，附件类型按内容嗅探判定；群聊里需 @机器人 才会下载附件），回复以**流式卡片**实时展示（正文打字机逐字更新、思考与工具过程进折叠面板、停止/出错有终态收口）；**频道命令**（当消息发送，带不带 `/` 均可）：「停止 / stop」远端叫停、「状态 / status」查询进度、「新会话 / new」解绑当前绑定另起对话（原会话保留在本地窗口）；进程重启自动补投断线期间的消息；群聊里 @机器人 也会触发回复（需在设置页开启「群聊 @ 触发」并把群 chat_id 配入会话白名单，未 @ 一律静默）。

**飞书开放平台应用需开通的权限/事件**：订阅 `im.message.receive_v1` 事件；开通「接收/发送消息」「获取会话历史消息」（补投递用）「获取消息中的资源文件」（附件下载用）「查看、评论、编辑和管理卡片」（cardkit:card，流式卡片必需——缺失时自动降级为收尾全文文本回复）。

- 配置存 `~/.himate/channels/feishu.json`（权限 600）。**2026-12-26 起不再校验白名单**：`allowedSenderIds` / `allowedChatIds` 字段保留在配置里但不参与放行判定（稳定后再按需启用），p2p 一律放行、群聊仍受「群聊 @ 触发」开关与 @ 门槛约束；`streaming` 字段控制流式卡片开关（缺省开启，卡片链路任何失败自动降级同步全文路径，绝不丢回复），`groupMention` 字段控制群聊 @ 触发开关（缺省关闭）。
- 已知限制：群聊仅在 @机器人 且「群聊 @ 触发」开启时响应（未 @ 静默）；WS 断线间隙（进程不重启）的消息不补投（群聊绑定一律不补投）；语音/视频消息暂不支持；卡片内超长回复（>24KB）自动截断+分段补发。详见 `docs/plans/PLAN-CHANNEL-GATEWAY.md`、`docs/plans/PLAN-FEISHU-UPGRADE.md`、`docs/plans/2026-12-08-PLAN-FEISHU-STREAMING-CARD.md` 与 `docs/superpowers/plans/2026-12-10-feishu-group-mention.md`。

## 架构速览

```
React 18 + Vite ──/api 代理──▶ Spring Boot 3.4
                                 ├─ IntentClassifier（规则 + LLM 兜底 + 遥测）
                                 ├─ AssistantRegistry（模型档案 × 链路 × 同步/流式，动态构建缓存）
                                 │   ├─ 工具：MCP(mcp.json) / 搜索(SearXNG|Tavily 路由+预算守卫) /
                                 │   │        WebFetch(直抓+Jina降级+SSRF防护) / Media /
                                 │   │        Memory(OpenViking) / UserMemory / Skills
                                 │   └─ 记忆：AutoCompactingChatMemory（token 阈值自动摘要）
                                 │           + FileChatMemoryStore(JSON 落盘)
                                 ├─ LlmOutputParser（防御式 JSON 解析）
                                 ├─ StreamHub（多窗口同步观看）
                                 ├─ SessionMetaStore（SQLite 会话/消息/配置收口）
                                 ├─ ModelProfileCatalog + ModelFactory（三协议动态建模）
                                 ├─ SkillRegistry（目录式 Agent Skills）
                                 ├─ MediaProviderRegistry（SenseNova 图片 / 本地 PPT）
                                 ├─ DependencyHealthChecker（深度自检）
                                 └─ FileStorageService（/files 静态映射）
```

详细规划见 [2026-12-04-PLAN-V3.md](./docs/plans/2026-12-04-PLAN-V3.md)（平台化 · 当前）/ [2026-12-04-PLAN-PRODUCTION.md](./docs/plans/2026-12-04-PLAN-PRODUCTION.md) / [2026-12-04-PLAN-V2.md](./docs/plans/2026-12-04-PLAN-V2.md)。

## 已知限制与后续计划

- 单机天花板：SQLite + 本地文件存储无横向扩展；访问密码只拦 API 调用，会话/共享记忆在登录用户间不隔离；`/files/**` 静态上传产物（消息内图片等）不在鉴权范围内——知道文件名即可匿名读取（文件名 UUID 不可枚举，消息接口泄露的 fileUrl 除外），需更强隔离时见 PLAN-AUTH §7 后续计划
- 管理端点默认只监听 `127.0.0.1`（`server.address`，可用 `SERVER_ADDRESS` 覆盖；「设置 → 运行环境 · 服务监听」保存后以 SQLite 为准、重启生效）并叠加回环来源过滤（`himate.api.local-only` 首次默认值，之后动态跟随服务监听配置）：局域网访问需在界面切到「局域网」并重启，两处才会同时放开。这样做的前提是同源前端 + 本机单用户。局域网模式现已强制鉴权：必须先在本机设置访问密码，全来源（含局域网）调用 `/api/**` 均需 Bearer token（30 天有效，改密码即全部下线重登）；初始密码设置仅限本机发起。公网部署仍不建议直接暴露——无 HTTPS、无用户间数据隔离
- 本地命令危险判定只是辅助拦截，不是沙箱：变量拼接/引号拆分等写法可以绕过。判定按破坏范围分档（2026-12-26 定）：FATAL（根/整盘/家目录/系统目录级不可逆破坏）硬拒无放行通道，GUARDED 弹人工确认卡（人肉审批是危险面的最后防线，未确认 60 秒自动拒绝）；解析不清的命令退回旧黑名单口径只弹卡不放行；ssh 引号内远端载荷在远端执行、不在管辖内（ssh localhost 例外场景见 ShellGuard 注释）；真正需要隔离时交给容器或受限账户
- Git 工具的六条边界：① commit/push 均免确认（2026-12-25 定案），推送目标由仓库自己的 remote 配置决定，模型改不了远端 URL（`remote` 参数只选已有名字）——但**误推一个你没打算推的分支、误提一个没打算提的 commit 不会有人拦**，靠提示词与 AGENTS.md 纪律约束，不给确认卡是刻意取舍（推送可回退、本地提交可 revert）；② `gitCommit` 不跑 pre-commit hook 之外的仓库自定义检查，hook 若改工作区文件，隔离索引通道不会把它带进提交（hook 的副作用仍可能留在工作区）；③ `gitCommit` 只拒**名单内**的敏感文件（`.env*` / 密钥 / 证书），名单外的私密内容照样能提交；④ 隔离索引只保证「不碰用户真实暂存区」，不保证 worktree / submodule 场景的边界行为，遇到报错按普通 git 排障；⑤ 文件类型门禁按**扩展名**分类（2026-12-29 起），未知扩展名才回退 NUL 嗅探，因此把可执行文件改名成 `.png` 能绕过——门禁防的是误操作与产物误入，不是恶意伪装；⑥ 体检看的是**工作区文件**的大小与类型，不是索引里的 blob：工作区版本与暂存版本不同时按工作区判，文件已 `git rm` 或为符号链接时直接放行（删除不增加仓库体积）
- 文件工具的允许目录是按真实路径校验的（符号链接解析后，悬空链接直接拒绝），但目录内的普通文件一律可读写：敏感名单只管文件名，名单外的私密内容（如笔记里的密码）不会被拦；确认只针对敏感文件的写入，读取不设确认；read_file/edit_file 有 8MB 单文件上限，read_file 默认每次 600 行分段（返回尾注提示续读），再大的文件也建议 grep 定位后按段读
- 遥测为进程内存量：重启归零，接 Micrometer/Prometheus 后可持久化
- PLAN-V3 剩余：MCP 热加载与管理界面、记忆管理 UI、技能启停、本地命令执行（详见 docs/plans/2026-12-04-PLAN-V3.md）
- 记忆遗忘/升格定时任务、MQE 多查询检索扩展：待 OpenViking 侧 API 支持后接入
- Reflection 评审员循环：成本较高，仅在质量敏感的离线场景考虑
- 多 agent 拆分：当前单 agent 四链路规模可控，暂不拆分
