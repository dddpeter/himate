# 原生工具与知识资产操作面探索（PLAN-NATIVE-TOOLS · v0.1 讨论稿）

> 状态：2026-12-05 探索稿。回答「是不是要开发一些原生工具，增删改查等等」。本轮已落地 MCP 粘贴批量导入、Skill 上传安装、技能按需资源读取；本文只讨论**下一批原生工具做什么、不做什么**。
> 相关：PLAN-V3 R3（MCP）/ R4（Skills）/ R5（本地命令）。

## 一、现状：模型已经能用什么

| 能力 | 现形态 | 缺口 |
|------|--------|------|
| 读文件/跑命令 | `ShellTools.executeCommand`（总闸 + off/confirm/auto + 黑名单 + 允许目录） | 需要模型拼命令行：引号/编码/跨平台易错；`cat` 大文件会撑爆上下文；删除/覆盖风险高 |
| 文档解析 | `DocumentTools`（PDF/Word/PPT/表格） | 只能解析上传文件，不能写回 |
| 媒体生成 | `MediaTools`（图/语音） | — |
| 记忆 | `MemoryTools`、`UserMemoryTools`、`HistoryRecallTools` | 已有读写与回溯，够用 |
| MCP / Skill 管理 | HTTP 端点 + 设置 Tab（本轮补齐批量导入、上传安装、删除、导入预览） | 只能人在界面操作，模型无法自助管理 |
| 领券 | `CouponTools`（业务专用） | — |

结论：**通用文件读写仍靠 Shell**，这是当前最大的体验与安全折点；MCP/Skill 管理已有完整人工入口，缺的是「模型自助」这一层，不是 CRUD 本身。

## 二、三类候选，分开判断

### A. 工作区文件工具（推荐先做）

`FileTools`：`listFiles`、`readFile`、`writeFile`、`appendFile`、`movePath`、`deletePath`（5~6 个工具）。

- 复用 `ShellSettings` 的「允许目录」作为唯一沙箱口径，不另造一套配置。
- `readFile` 支持按行区间读取（默认前后 200 行上限），解决 `cat` 大文件爆上下文。
- `writeFile` 默认整文件覆盖需 `confirm`；`deletePath` 一律 `confirm`（与仓库红线一致：破坏性操作先确认）。
- 返回结构化 `{path, bytes, lines, truncated}`，比 shell 文本更可核对。
- 收益：跨平台、可审计、少一次命令行解析、降低误删风险。**不替代 Shell**（仍需跑构建/脚本）。

验收：允许目录内读写成功；目录外被拒；删除需确认；1 万行文件分段读取不超限；单测覆盖路径穿越与符号链接。

### B. MCP / Skill 管理工具（建议只做只读）

`listMcpServers`、`previewMcpImport`（已实现后端 dryRun）、`listSkills`、`readSkillResource`（已实现）。

- 写操作（导入/删除/安装）**不建议默认暴露给模型**：一次误调用就会改用户全局配置或落盘任意技能包，且没有「回滚」按钮。
- 若以后要做写工具：只允许 `target=user`、必须 `confirm`、写入前展示 diff、操作写审计日志，并保留本轮管理端同款校验（stdio 跳过、zip 穿越拒绝）。

### C. 业务数据 CRUD（不建议）

会话/消息/记忆已有 SQLite 端点与专用工具（`historyRecall`、memory 工具）。再开通用「SQL/表 CRUD」会让模型绕过压缩、权限和会话隔离，收益小于风险。**不做。**

## 三、建议顺序与成本

1. **FileTools（A）**：0.5~1 天。新增 `tools/FileTools` + 复用 `ShellSettings` 判定 + 6 个单测 + 只读工具无确认。推荐下一轮直接做。
2. **MCP/Skill 只读工具（B 的只读部分）**：2~3 小时。「模型能自查配置」比「模型能改配置」安全且立刻有用。
3. **管理写工具（B 的写部分）**：暂缓，等 A/B 只读跑稳、有审计与确认回执再评估。

## 四、明确不做

- 通用 SQL / 表级 CRUD：破坏会话隔离与迁移约束。
- 无确认的文件删除、递归覆盖、跨允许目录写入。
- 让模型直接改 `~/.agents/skills`（用户目录）或项目级 mcp.json：人工入口已足够，避免误改开发中配置。
- 另起一套「文件工具专用白名单」：同一套 `ShellSettings` 口径，避免两处配置漂移。

## 五、待用户拍板

先做 A（工作区文件工具）还是先做 B 只读（MCP/Skill 自查）？默认建议 A，因为它同时改善日常改文件与降低 shell 误操作风险。