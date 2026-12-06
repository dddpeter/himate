# PLAN-MEDIA-UI：.env 配置全面界面化 + 图片生成多 Provider

> 状态：已实施完成（2026-12-06）。R1/R2/R3/R4 全部落地：
> - R1 commit 2a09f56：后端媒体多实例（media_providers 表 + 工厂 + Registry reload + 迁移 + 管理端点）
> - R2 commit 7b388bc：前端「设置 → 媒体」Tab（实例卡片/编辑抽屉/在线测试/能力开关）
> - R3 commit 7d2fff8：SearXNG 连接 + Agent 参数 + HQAI 凭证入 DB（三项全部界面化即时生效）
> - R4：.env.example 重写注释、README/ARCHITECTURE 同步、本状态更新
> 验证：后端 544 测试全绿 + tsc/vite build 通过 + 端到端（临时端口实启动验证迁移/CRUD/测试端点/设置）。
> 一句话：把 `.env.example` 里所有「用户可运营」的配置项搬进管理界面；图片生成从「编译期单实例」改为「界面可配多实例」，改完即时生效，不重启。
> 一句话：把 `.env.example` 里所有「用户可运营」的配置项搬进管理界面；图片生成从「编译期单实例」改为「界面可配多实例」，改完即时生效，不重启。

## 背景与目标

### 现状盘点（.env.example 全量对照）

| .env 项 | 现状 | 本次归宿 |
|---|---|---|
| `JAVA_HOME` | 部署级 | **不做**（保持 env，属构建环境非运行配置） |
| `HQAI_KEY_ID/SECRET_KEY` | env 持有凭证本体，DB 档案仅引用（AiConfig 设计如此） | R3：凭证本体入 DB，hqai 档案在模型 Tab 可编辑（删 env 后不再依赖） |
| `HQAI_BASE_URL/MODEL_NAME` | 已随档案入 DB | 已可界面改，无需动 |
| `LLM_TEMP_*`（温度分档） | env/yml，每请求读取 | R3：app_config + 「Agent 参数」设置，即时生效 |
| `AGENT_RESEARCH_MAX_SEARCHES` | env/yml | R3：app_config + 「Agent 参数」，即时生效 |
| `SEARXNG_*`（连接 4 项） | env/yml | R3：SettingsWebTab 增补连接配置 |
| `AGENT_WEB_FETCH_*` / `TAVILY_API_KEY` | ✅ 已 UI 化（WebFetchSettings/WebSearchSettings） | 无需动 |
| `OPENVIKING_*` | ✅ 已 UI 化（SharedMemorySettings） | 无需动 |
| `SENSENOVA_*` / `MEDIA_IMAGE_*` | env/yml，Bean 编译期装配 | **R1/R2：媒体设置 Tab，多 Provider 实例** |
| `STORAGE_LOCAL_PATH` | 部署级 | **不做**（存量文件路径迁移风险大于收益） |
| `MCP_SEARCH_*` / `MCP_DATABASE_*` | 旧版兼容项，mcp.json 已接管 | **不做**（标记废弃候选，后续 PLAN 清理） |
| `COUPON_*` | ✅ 已 UI 化（CouponSettings） | 无需动 |

### 图片生成结构性问题

- `SenseNovaImageProvider` 是 `@ConditionalOnProperty` 单例 Bean：**一个厂商只能一个实例**（无法配两个 SenseNova 账号），改配置必须重启。
- `MediaProviderRegistry` 启动期一次构建索引，运行期不可变。
- 无 Key 时整个 provider 不注册，用户只能翻日志才知道「为什么画不了图」。

### 目标

1. 图片生成支持界面配置 **多个 provider 实例**（同名厂商可多实例、不同厂商混配），支持启停/优先级/默认/在线测试，保存即时生效。
2. `.env` 中所有用户可运营项全部界面化（见上表归宿），`.env.example` 退化为「部署级项 + 首次默认值示例」。

## 关键决策

| 决策 | 结论 |
|---|---|
| 事实源 | 新表 `media_providers`（一行一实例），对齐 `model_providers` 表先例；能力级开关（download-to-local、默认 provider）走 app_config KV |
| 多实例模型 | 配置从 `Map<name, Provider>` 改为实例列表：`id`（用户可读，如 `sensenova-2`）+ `type`（厂商类型，决定实现类）+ name/enabled/priority/endpoint/apiKey/model/params |
| Bean 模型 | 现役 provider 去 `@ConditionalOnProperty` Bean 化，改为 `MediaProviderFactory`（`@Component` 单例，`type()` + `create(entity)`）；Registry 持有 volatile 索引，`reload()` 整表替换（照 WebFetchSettings 运行时生效模式），请求线程无锁读 |
| env/yml 迁移 | 沿用 AiConfig 模式：首次启动把 yml `media.providers.sensenova` + env `SENSENOVA_*` 迁入表，标记 `media_env_migrated` 置位后 env 不再生效 |
| API Key 安全 | GET 回显打码（`****` + 尾 4 位）；保存时空值/打码值 = 保留原值；SQLite 明文存储与 model_profiles 现状一致（单机本场景接受，README 已有说明） |
| 在线测试 | `POST /media/providers/{id}/test`：真实发一次最小生成请求，回显成功/失败/耗时/错误详情——「没配 Key 为什么画不了图」在界面上直接可见 |
| 默认 provider | `media.image.default-provider` 落 app_config，界面下拉选实例（含空值 = 按优先级） |
| 路由兼容 | `MediaProvider.name()` 语义改为「实例 id」，新增 `type()`；`MediaResult.providerName`、default-provider 匹配逻辑随之对齐，`generate()` 签名不动（MediaTools 链路无感） |
| audio/ppt | 本期不做多实例（仅 local-ppt 本地实现无凭证）；default-provider 下拉随 R2 顺带展示 |

## 分阶段任务

### R1 后端：媒体多实例改造
- `db/DbConfig`：建表 `media_providers`（id, type, name, enabled, priority, endpoint, api_key, model, params_json, created_at, updated_at）+ 启动迁移（读 yml/env → 首次入库 → 置标记）。
- `media/`：
  - 新接口 `MediaProviderFactory`；`SenseNovaImageProvider` 改造为工厂产物（构造收配置，去条件注解）。
  - `MediaProviderRegistry`：构造注入改为「表加载 + 工厂构建 + volatile 索引」，新增 `reload()`；保存/启停/删除后调用。
  - `MediaSettings`（新，照 NetworkSettings 模式）：`media.image.default-provider`、`download-to-local` 走 app_config。
  - env 迁移类 `MediaEnvMigrator`（照 AiConfig：`media_env_migrated` 标记，幂等）。
- `controller/MediaController`（新）：
  - `GET/POST/PUT/DELETE /api/v1/himate/media/providers`（列表脱敏 / 新增 / 修改 / 删除）
  - `POST /api/v1/himate/media/providers/{id}/test`
  - `GET/PUT /api/v1/himate/media/settings`
  - 照 LocalOnlyFilter 先例：端点均在管理 API 前缀下，受本机限制过滤保护。
- 单测：迁移幂等、Registry reload 并发、打码与「空值保留原值」、测试端点错误透传。

### R2 前端：「设置 → 媒体」Tab
- `components/Settings/SettingsMediaTab.tsx`（新）+ client API + types + `SettingsDrawer.tsx` 挂 Tab。
- Provider 实例卡片列表：启停 switch、priority、默认单选、编辑抽屉（type 下拉：sensenova，预留 dall-e/wanx 扩展位；params 键值对编辑）、删除（二次确认）、**在线测试按钮**（显示耗时与错误）。
- api-key 输入框：回显打码，空值提交 = 不修改，placeholder 提示。
- 能力级设置区：画图默认 provider 下拉、下载到本地开关。

### R3 其余 .env 项 UI 化
- **SearXNG 连接**：`SearxngSettings`（app_config，首次默认值取 env）→ `SettingsWebTab` 增补「SearXNG 连接」分组（enabled/base-url/language/max-results）；`SearXNGSearchEngine` 改读 Settings，改完下一轮搜索生效。
- **Agent 参数**：`AgentTuningSettings`（app_config）→ SettingsRuntimeTab（或新「Agent」分组）：四档温度 + 研究预算；`AiConfig.temperatureOf` 与 `GuardedSearchTool` 预算改读 Settings，即时生效。
- **HQAI 凭证入 DB**：hqai 协议档案增加 keyId/secretKey 字段（模型 Tab 编辑，打码同上）；AiConfig 迁移逻辑保持向后兼容（env 有值且 DB 无凭证时仍导入）。

### R4 文档与收尾
- `.env.example` 重写注释：剩余项标注「部署级（不做界面）」或「仅首次默认值（界面可改，改后以 DB 为准）」。
- README / ARCHITECTURE 同步「设置 → 媒体」章节；本 PLAN 状态更新为已完成。

## 落点汇总

- 后端：`db/DbConfig`、`media/`（Factory/Registry/Settings/Migrator）、`media/provider/SenseNovaImageProvider`、`controller/MediaController`、`search/SearxngSettings`、`config/AiConfig`、`tools/GuardedSearchTool`
- 前端：`components/Settings/SettingsMediaTab.tsx`、`SettingsWebTab.tsx`、`SettingsRuntimeTab.tsx`、`SettingsModelTab.tsx`（hqai 凭证）、client API、types
- 文档：`.env.example`、README、ARCHITECTURE

## 验证

- `mvn test -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target` 全量通过（本机 tmpdir 坑照避）+ `npm run build`。
- 端到端：界面新增第二个 SenseNova 实例（不同 Key）→ 在线测试通过 → 设为默认 → 聊天「生成图片」路由到新实例且结果落本地；改温度/研究预算下一轮对话即生效；重启后配置保持。

## 风险与注意

- Registry reload 并发：volatile 整表替换，禁止原地改索引（照 WebFetchSettings 先例）。
- 旧升级路径：已有用户 DB 里 `media_env_migrated` 不存在 → 首次升级自动迁移现役 sensenova 配置，行为无缝。
- 工作区有并行 Agent 会话开发：按主题快拆快提，R1/R2 各自独立成 commit；push 前编译 + 全量单测。
- ShellGuard/敏感词：实施时写文件走工具直写，不走 shell 拼接。
