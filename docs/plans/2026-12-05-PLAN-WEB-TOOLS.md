# PLAN-WEB-TOOLS：联网工具（web_fetch 网页抓取 + web_search 双引擎）

> 状态：实施中（2026-12）。前置调查：agents-flex `agents-flex-tool-webfetch` 移植 + LangChain4j 官方 Tavily 模块。

## 背景与目标

RESEARCH 链路已有 SearXNG 搜索（只有标题+摘要），模型无法深入阅读页面；本计划补齐：

1. **web_fetch 工具**：参考 agents-flex `WebFetchTool`——HTTP 直抓 → 正文不足时降级 Jina Reader（`r.jina.ai`）→ flexmark 转 Markdown → 截断。用 JDK HttpClient 重写，并补上 agents-flex 缺失的 **SSRF 防护**（agents-flex 源码里内网拦截被注释掉了）。
2. **web_search 双引擎**：引入 `langchain4j-web-search-engine-tavily:1.18.0-beta28`（与 core 1.18.0 对齐），`RoutingSearchEngine` 按 SQLite 配置在 SearXNG / Tavily 间运行时切换，Tavily 惰性构建（改 key 无需重启）。`GuardedSearchTool` 预算门面复用不动。
3. **四件套开关**：yml 首次默认值 + SQLite `app_config` 运行时覆盖 + `/api/v1/himate/tools/web` 端点 + 设置抽屉「联网」Tab。

## 关键决策

| 决策 | 结论 |
|---|---|
| 搜索引擎 | SearXNG 与 Tavily 二选一可切换（默认 searxng；选 tavily 未配 key 自动回退 searxng） |
| 抓取降级 | 允许 Jina Reader，独立开关（默认开）；URL 会发给该第三方，界面有隐私提示 |
| SSRF | 每次请求含**重定向每一跳**校验：仅 http/https、拒 userinfo、DNS 解析全部 IP 须公网（loopback/私网/链路本地/CGNAT/组播全拒） |
| 注册范围 | web_fetch 挂 CHAT + RESEARCH（始终注册 + 工具内读总闸，照 SkillTools 模式）；web_search 维持仅 RESEARCH |
| 预算 | web_fetch 每会话 12 次硬预算（照 GuardedSearchTool 的 @ToolMemoryId 计数） |
| 缓存 | URL → 内容 15 分钟 TTL / 128 条（照 SearXNGSearchEngine 治理模式） |

## 落点

- 新包 `top.dddpeter.himate.web`：`WebFetchProperties` / `WebFetchSettings` / `UrlGuard` / `CharsetDetector` / `WebPageFetcher` / `WebFetchTools`
- `search/`：新增 `WebSearchSettings`、`RoutingSearchEngine`；`SearchConfig` 条件装配下移到方法级
- `AssistantRegistry` 注册、`WebToolsController` 端点、前端 `SettingsWebTab` + client API + types
- 依赖：`langchain4j-web-search-engine-tavily`、`flexmark-html2md-converter:0.64.8`

## 验证

`mvn test -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target` 全量通过（含 UrlGuard / WebFetchTools 本地 HttpServer 全链路 / RoutingSearchEngine 委托单测）+ `npm run build` + 设置界面切换 Tavily 端到端。
