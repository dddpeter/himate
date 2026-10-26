# chat-demo-ep · 数字员工

基于 Spring Boot 3.4 + LangChain4j 1.18 的「数字员工」聊天系统：流式对话、文档问答、联网调研、图片/PPT 生成、OpenViking 共享记忆。

## 功能总览

| 能力 | 说明 | 依赖 |
|---|---|---|
| 流式对话 | SSE 逐 token 输出，中文正常 | HQAI 凭证（必需） |
| 文档问答 | 上传 .pdf/.docx/.pptx/.txt，基于文档内容问答 | 无 |
| 联网调研 | SearXNG 联网搜索 + 多轮检索，输出带来源标注的结构化报告 | SearXNG（可选） |
| 图片生成 | SenseNova 文生图，产出本地化 URL | SENSENOVA_API_KEY（可选） |
| PPT 生成 | LLM 大纲 + Apache POI 渲染 .pptx，可下载 | 无（本地） |
| 共享记忆 | OpenViking 语义召回/保存，跨会话团队记忆 | OpenViking（可选） |
| 会话管理 | 前端多会话切换/删除；后端会话记忆文件持久化 | 无 |
| MCP 工具 | MCP Server 工具接入（tools-mcp 配置） | 无 |

## 快速开始

### 1. 后端（backend/）

环境：JDK 21（注意：JDK 25 与本项目 Lombok 1.18.36 注解处理器不兼容，须用 21）、Maven 3.9+。

```bash
cd backend

# 必需：HQAI 凭证（缺失时启动进入降级模式，聊天不可用）
export HQAI_KEY_ID=<你的应用KeyId>
export HQAI_SECRET_KEY=<你的SecretKey>
export HQAI_MODEL_NAME=deepseek-flash   # 须在该凭证授权模型列表内

# 可选：联网调研（不配则调研退化为模型自身知识）
export SEARXNG_BASE_URL=http://<searxng-host>:8080

# 可选：图片生成（不配则画图返回降级文案，图片能力自动下线）
export SENSENOVA_API_KEY=<你的key>

# 可选：OpenViking 共享记忆（不配则记忆工具不注册）
export OPENVIKING_ENABLED=true
export OPENVIKING_BASE_URL=http://localhost:1933

mvn spring-boot:run
# 默认 8080；GET /api/v1/digital-employee/health 应返回 UP
```

> 历史版本曾在 `application.yml` 中内置演示凭证，现已全部移除，仅从环境变量读取。若在旧版控制台见到已泄漏的 SenseNova key，请在平台侧轮换。

### 2. 前端（frontend/）

```bash
cd frontend
npm install
npm run dev   # http://localhost:5173，Vite 已代理 /api → 8080
```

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

## API 一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/digital-employee/health` | 健康检查 |
| POST | `/api/v1/digital-employee/chat` | 同步聊天 |
| POST | `/api/v1/digital-employee/chat/stream` | 流式聊天（SSE） |
| POST | `/api/v1/digital-employee/upload` | 文件上传（≤20MB，白名单 .pdf/.docx/.pptx/.txt） |
| DELETE | `/api/v1/digital-employee/sessions/{id}` | 删除会话（内存+持久化文件） |

SSE 事件：`text`（增量 token）/ `tool_call` / `tool_result` / `media`（图片/音频/PPT URL）/ `error` / `done`。

## 配置参考（application.yml）

| 键 | 默认 | 说明 |
|---|---|---|
| `hqai.key-id` / `hqai.secret-key` | 空（环境变量注入） | HQAI 网关凭证 |
| `hqai.model-name` | deepseek-flash | 模型名 |
| `searxng.base-url` | 空 | SearXNG JSON API 地址 |
| `media.providers.sensenova.api-key` | 空 | SenseNova 凭证 |
| `storage.local-path` | /data/files | 上传/生成文件与会话记忆根目录 |
| `openviking.enabled` | false | 共享记忆开关 |
| `openviking.base-url` | http://localhost:1933 | OpenViking 服务地址 |
| `openviking.search-limit` | 5 | 单次召回条数 |

## 测试

```bash
cd backend && mvn test   # 12 个用例：OpenViking 契约/降级、MemoryTools 文案、PPT 生成/容错
```

## 架构速览

```
React 18 + Vite ──/api 代理──▶ Spring Boot 3.4
                                 ├─ IntentClassifier（规则路由：聊天/文件/调研/媒体）
                                 ├─ AiServices（LangChain4j）
                                 │   ├─ 工具：MCP / SearXNG / Media / Memory(OpenViking)
                                 │   └─ 记忆：MessageWindowChatMemory + FileChatMemoryStore(JSON 落盘)
                                 ├─ MediaProviderRegistry（SenseNova 图片 / 本地 PPT）
                                 └─ FileStorageService（/files 静态映射）
```

详细规划见 [PLAN-V2.md](./PLAN-V2.md)。
