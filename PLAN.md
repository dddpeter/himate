# 数字员工（Digital Employee）实施计划

> 技术栈：Spring Boot 3.4 + Java 21 + LangChain4j 1.18.0（原生 MCP + HQAI 透穿接口）+ SearXNG 搜索 + React 18 + TypeScript + Vite
> 项目路径：`/works/workspace/ai/chat-demo`

---

## 〇、技术选型校正（2026-07-23 更新）

原计划引用的 LangChain4j 0.35.0 / MCP 0.8.0 均已过时。本项目采用当前稳定版本：

| 组件 | 版本 | 说明 |
|------|------|------|
| Java | 21 (LTS) | 环境已装 |
| Spring Boot | 3.4.x | 适配 Java 21 |
| LangChain4j | **1.18.0** | GA 版，高层 AiServices API |
| `langchain4j-open-ai` | 1.18.0 | OpenAI 兼容协议（通过 customHeaders 接 HQAI 透穿） |
| `langchain4j-mcp` | **1.18.0-beta28** | 原生 MCP 客户端，**无需自写 McpToolFactory** |
| MCP 传输 | `StreamableHttpMcpTransport` | 协议 `2025-11-25`（推荐，替代旧版 SSE） |
| HQAI 透穿接口 | `kimi-k2.6` | `X-API-Key`+`X-Secret-Key` 认证，支持多模态/thinking |
| SearXNG | `http://localhost:18080` | 元搜索引擎，自实现 `WebSearchEngine` 适配器 |
| React | 18 + Vite 5 | TypeScript 严格模式 |

**关键架构变更**：原计划的 `McpToolFactory`/`McpToolAdapter` 自定义包装**完全删除**。LangChain4j 1.x 内置 `McpToolProvider`，直接把多个 `McpClient` 聚合后喂给 `AiServices.toolsFrom(...)`。

---

## 一、项目结构

```
chat-demo/
├── backend/                          # Spring Boot 后端
│   ├── pom.xml
│   ├── mvnw / mvnw.cmd               # Maven Wrapper
│   └── src/main/
│       ├── java/com/example/digitalemployee/
│       │   ├── DigitalEmployeeApplication.java
│       │   ├── config/
│       │   │   ├── AiConfig.java              # LLM Model Bean（经本地代理接 HQAI 透穿）
│       │   │   ├── McpConfig.java             # MCP Client / ToolProvider Bean（新）
│       │   │   ├── SearchConfig.java          # SearXNG 搜索引擎 + WebSearchTool Bean（新）
│       │   │   └── CorsConfig.java            # 跨域
│       │   ├── controller/
│       │   │   ├── HqaiProxyController.java   # HQAI 透穿接口本地代理（路径映射+认证注入+流式透传）
│       │   │   └── DigitalEmployeeController.java
│       │   ├── search/
│       │   │   └── SearXNGSearchEngine.java   # SearXNG → WebSearchEngine 适配器（新）
│       │   ├── controller/
│       │   │   └── DigitalEmployeeController.java  # REST + SSE
│       │   ├── service/
│       │   │   ├── DigitalEmployeeService.java     # 核心编排（意图分发）
│       │   │   ├── DigitalEmployeeAssistant.java   # AiService 接口（@SystemMessage）
│       │   │   └── StreamingAssistant.java         # 流式 AiService 接口
│       │   ├── tools/
│       │   │   ├── DocumentTools.java         # 文档解析（PDF/Word/PPT）@Tool
│       │   │   ├── MediaTools.java            # 媒体生成（图片/音频/PPT）@Tool
│       │   │   └── FileStorageService.java    # 本地文件存储
│       │   └── model/
│       │       ├── ChatRequest.java
│       │       ├── ChatResponse.java
│       │       ├── SseEvent.java              # SSE 事件封装
│       │       └── Intent.java                # 意图枚举
│       └── resources/
│           └── application.yml
│
└── frontend/                         # React 前端
    ├── package.json
    ├── vite.config.ts
    ├── tsconfig.json
    ├── index.html
    └── src/
        ├── main.tsx
        ├── App.tsx
        ├── types/index.ts             # TS 类型
        ├── stores/chatStore.ts        # Zustand
        ├── hooks/useSSE.ts            # SSE 流式接收
        ├── api/client.ts              # axios 实例 + 基址
        └── components/Chat/
            ├── ChatWindow.tsx
            ├── MessageList.tsx
            ├── MessageItem.tsx
            ├── InputArea.tsx
            ├── ToolTrace.tsx
            └── *.css
```

**与原计划差异**：
- 删除 `mcp/McpToolFactory.java` → 改用 `config/McpConfig.java` 配置原生 `McpToolProvider`
- 新增 `model/SseEvent.java` 统一 SSE 序列化
- 新增 `frontend/api/client.ts` 集中管理请求基址
- 新增 `mvnw` 保证构建可复现

---

## 二、后端实施步骤

### Step 1：Maven 依赖（pom.xml）

```xml
<properties>
  <java.version>21</java.version>
  <langchain4j.version>1.17.2</langchain4j.version>
</properties>

<dependencies>
  <!-- Spring Boot -->
  <dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-web</artifactId>
  </dependency>

  <!-- LangChain4j 核心 + OpenAI 兼容供应商 + 原生 MCP -->
  <dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j</artifactId>
    <version>${langchain4j.version}</version>
  </dependency>
  <dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-open-ai</artifactId>
    <version>${langchain4j.version}</version>
  </dependency>
  <dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-mcp</artifactId>
    <version>${langchain4j.version}</version>
  </dependency>

  <!-- 文档解析 -->
  <dependency><groupId>org.apache.pdfbox</groupId><artifactId>pdfbox</artifactId><version>3.0.3</version></dependency>
  <dependency><groupId>org.apache.poi</groupId><artifactId>poi-ooxml</artifactId><version>5.3.0</version></dependency>

  <!-- 工具 -->
  <dependency><groupId>org.projectlombok</groupId><artifactId>lombok</artifactId><optional>true</optional></dependency>
  <dependency><groupId>com.alibaba.fastjson2</groupId><artifactId>fastjson2</artifactId><version>2.0.53</version></dependency>
</dependencies>
```

> 注意：`langchain4j-mcp` 已传递依赖 MCP Java SDK 2.x，**不要**单独引入 `io.modelcontextprotocol` 坐标以免版本冲突。

### Step 2：配置文件（application.yml）

```yaml
server:
  port: 8080

spring:
  servlet:
    multipart:
      max-file-size: 100MB
      max-request-size: 100MB

hqai:
  # HQAI 透穿接口凭证（在管理后台 → 应用管理 → API密钥 获取）
  key-id: ${HQAI_KEY_ID:}        # X-API-Key
  secret-key: ${HQAI_SECRET_KEY:} # X-Secret-Key
  llm:
    model-name: ${HQAI_MODEL_NAME:kimi-k2.6}
    timeout: 120s

searxng:
  enabled: ${SEARXNG_ENABLED:true}
  base-url: ${SEARXNG_BASE_URL:http://localhost:18080}
  language: ${SEARXNG_LANGUAGE:zh-CN}
  max-results: ${SEARXNG_MAX_RESULTS:8}

mcp:
  servers:
    search:
      url: ${MCP_SEARCH_URL:http://localhost:3000/mcp}
      enabled: ${MCP_SEARCH_ENABLED:false}

storage:
  local-path: ${STORAGE_LOCAL_PATH:/data/files}
```

### Step 3：AiConfig.java + HqaiProxyController — HQAI 透穿接口接入

**问题**：LangChain4j 的 `OpenAiChatModel` 固定在 baseUrl 后拼接 `/chat/completions`，
而 HQAI 透穿接口路径是 `/api/v1/ai/chat/passthrough`，不含此后缀，无法直接命中。

**方案**：在本服务内做**路径映射代理**。LangChain4j baseUrl 指向本地 `http://localhost:8080/proxy/v1`，
它请求 `/proxy/v1/chat/completions`；`HqaiProxyController` 把请求体原样转发到 HQAI 透穿接口，
注入 `X-API-Key`/`X-Secret-Key` 认证头，响应（含 SSE 流）原样透传。

```
LangChain4j  →  POST /proxy/v1/chat/completions（本地）
                    ↓ HqaiProxyController 转发
HQAI 透穿    →  POST https://hqai-gw.e-hqins.com/api/v1/ai/chat/passthrough
                    + X-API-Key / X-Secret-Key
                    ↓ 响应原样返回（含 SSE 流式）
LangChain4j  ←  OpenAI 标准格式响应
```

| 组件 | 说明 |
|------|------|
| `AiConfig` | baseUrl=`http://localhost:8080/proxy/v1`，apiKey 占位 |
| `HqaiProxyController` | `@RequestMapping("/proxy/v1")`，流式透传到透穿接口 |

```java
// AiConfig: LangChain4j 指向本地代理
private static final String LOCAL_PROXY_BASE = "http://localhost:8080/proxy/v1";

OpenAiChatModel.builder()
    .baseUrl(LOCAL_PROXY_BASE)    // → /proxy/v1/chat/completions
    .apiKey("proxy")              // 占位：认证由代理注入
    .modelName("kimi-k2.6")
    .build();

// HqaiProxyController: 转发到透穿接口
@RequestMapping("/proxy/v1/chat/completions")
public void proxyChat(@RequestBody byte[] body, HttpServletResponse response) {
    // 注入 X-API-Key/X-Secret-Key，流式透传响应
}
```

> **降级**：未配置 `hqai.key-id`/`hqai.secret-key` 时，`HqaiProxyController` 不启用（`@ConditionalOnProperty`），
> LangChain4j 回退 demo 端点，流式降级为同步+分句推送。
> 参考：[HQAI 平台应用对接指南](https://hengqinlife.feishu.cn/docx/UcAHdnc07oFS6dxiLGKcyCZvnrh)

> **透穿接口用途**：`/api/v1/ai/chat/passthrough` 用于直接 HTTP 多模态调用（图片/视频识别、
> thinking 参数），由后端自行发起（如 `RestClient`/`HttpClient`），不走 LangChain4j 模型层。
>
> **降级**：未配置任何凭证时，回退 demo 端点（`gpt-4o-mini`，流式不支持中文），
> 流式接口自动降级为「同步+分句推送」。
> 参考：[HQAI 平台应用对接指南](https://hengqinlife.feishu.cn/docx/UcAHdnc07oFS6dxiLGKcyCZvnrh)

### Step 4：McpConfig.java — 原生 MCP 装配（替换原 McpToolFactory）

核心：用 `StreamableHttpMcpTransport` + `DefaultMcpClient` + `McpToolProvider`。

```java
@Configuration
public class McpConfig {

    // 每启用的 server 构造一个 McpClient（Streamable HTTP 传输）
    @Bean(destroyMethod = "close")
    public McpClient searchMcpClient(@Value("${mcp.servers.search.url:}") String url,
                                     @Value("${mcp.servers.search.enabled:false}") boolean enabled) {
        if (!enabled || url.isEmpty()) return null;
        McpTransport transport = StreamableHttpMcpTransport.builder()
            .url(url).protocolVersion("2025-11-25")
            .timeout(Duration.ofSeconds(60)).build();
        return DefaultMcpClient.builder()
            .key("search").transport(transport)
            .toolExecutionTimeout(Duration.ofSeconds(60)).build();
    }

    // 聚合所有启用的 client；failIfOneServerFails=false 保证单点失败不影响其余
    @Bean
    public McpToolProvider mcpToolProvider(List<McpClient> clients) {
        List<McpClient> active = clients.stream().filter(Objects::nonNull).toList();
        return McpToolProvider.builder()
            .mcpClients(active).failIfOneServerFails(false).build();
    }
}
```

`McpToolProvider` 实现了 `ToolProvider` 接口，可直接 `.toolProvider(mcpToolProvider)` 传给 AiServices，无需任何包装类。

### Step 4.5：SearchConfig.java — SearXNG 搜索集成

LangChain4j 1.x **没有原生 SearXNG 模块**，但有标准的 `WebSearchEngine` 接口（`dev.langchain4j.web.search`）。
本项目自实现 `SearXNGSearchEngine implements WebSearchEngine`，把 SearXNG 的 `/search?format=json` 桥接为标准接口，
再通过 `WebSearchTool.from(engine)` 包装成 LLM 可调用的 `searchWeb(query)` 工具。

**字段映射**：`title→title`、`url→URI`、`content→snippet`、`engine/publishedDate→metadata`。
**过滤**：仅保留 `category=general/web` 的网页结果（跳过 images/videos/answer）。

| 类 | 位置 | 说明 |
|----|------|------|
| `SearXNGSearchEngine` | `search/` | 实现 `WebSearchEngine`，JDK HttpClient 调 SearXNG JSON API |
| `SearchConfig` | `config/` | 注册 `WebSearchEngine` + `WebSearchTool` Bean，`@ConditionalOnProperty(searxng.enabled)` |

```java
@Bean
public WebSearchEngine searxngSearchEngine(...) {
    return new SearXNGSearchEngine(baseUrl, language, maxResults);
}
@Bean
public WebSearchTool webSearchTool(WebSearchEngine engine) {
    return WebSearchTool.from(engine);  // 暴露 searchWeb(@Tool) 给 LLM
}
```

RESEARCH 意图同时注册 `WebSearchTool` + MCP 工具 + `maxToolCallingRoundTrips(10)`，支持多轮自主搜索。

### Step 5：DocumentTools.java — 文档解析（@Tool）

| 方法 | 说明 |
|------|------|
| `parsePdf(filePath)` | PDFBox 3.x 解析 |
| `parseWord(filePath)` | POI XWPF |
| `parsePpt(filePath)` | POI XSLF |
| `parseDocument(filePath, fileType)` | 统一分发入口 |

均用 `@Tool` 注解暴露给 LLM。文件上传先经 `FileStorageService` 落盘。

### Step 6：MediaTools.java — 媒体生成（@Tool, Mock）

| 方法 | 说明 | 当前实现 |
|------|------|---------|
| `generateImage(description, style)` | 图片生成 | 返回占位图 URL |
| `textToSpeech(text, voiceType)` | TTS | 返回占位音频 URL |
| `generatePpt(topic, outlineJson)` | PPT | 返回 Markdown 大纲 |

接口稳定，后续替换为真实服务（DALL-E/通义万相、讯飞、POI 生成 .pptx）。

### Step 7：DigitalEmployeeAssistant.java — AiService 接口

```java
public interface DigitalEmployeeAssistant {
    @SystemMessage("你是数字员工通用助手...")
    String chat(@UserMessage String message, @MemoryId Object sessionId);

    @SystemMessage("你是文档分析专家，基于以下文档内容回答：\n{{doc}}")
    String answerAboutDocument(@V("doc") String doc, @UserMessage String question);

    @SystemMessage("你是调研分析师，使用工具进行多轮检索后给出结构化报告")
    String research(@UserMessage String message, @MemoryId Object sessionId);
}
```

### Step 8：DigitalEmployeeService.java — 核心编排

```
chat(request)
  ├── classifyIntent(request)        # 规则意图识别（非 LLM，省 token）
  │     ├── hasFile                     → FILE_QA
  │     ├── contains("调研/研究/分析")   → RESEARCH
  │     ├── contains("生成图片/画")      → MEDIA(image)
  │     ├── contains("语音/朗读")        → MEDIA(audio)
  │     ├── contains("ppt/演示文稿")     → MEDIA(ppt)
  │     └── default                     → SIMPLE_CHAT
  └── switch(intent)
        ├── SIMPLE_CHAT  → assistant.chat()
        ├── FILE_QA      → DocumentTools.parse → answerAboutDocument()
        ├── RESEARCH     → AiServices.builder(research)
        │                   .toolProvider(mcp).tools(webSearchTool)
        │                   .maxToolCallingRoundTrips(10).build().research()  # 多轮搜索
        └── MEDIA_*      → MediaTools 直接调用
```

流式 `chatStream(request, emitter)`：
- 用 `StreamingChatLanguageModel` 构建 `TokenStream`
- `onNext(token)` → SSE `event:text`
- LLM 触发工具 → SSE `event:tool_call` / `event:tool_result`
- `onComplete` → SSE `event:done`
- `onError` → SSE `event:error`

### Step 9：DigitalEmployeeController.java — REST 接口

| 接口 | 方法 | 说明 |
|------|------|------|
| `/api/v1/digital-employee/chat` | POST | 同步聊天 |
| `/api/v1/digital-employee/chat/stream` | POST (SSE) | 流式聊天，返回 `SseEmitter` |
| `/api/v1/digital-employee/upload` | POST | 文件上传 |
| `/api/v1/digital-employee/health` | GET | 健康检查 |

---

## 三、前端实施步骤

### Step 1：项目初始化（Vite + React-TS）

```bash
cd /works/workspace/ai/chat-demo/frontend
npm create vite@latest . -- --template react-ts
npm install zustand axios dayjs
npm install -D @types/node
```

### Step 2：类型定义（types/index.ts）

```typescript
export interface Message {
  id: string
  role: 'user' | 'assistant'
  type: 'text' | 'file' | 'image' | 'audio' | 'ppt'
  content: string
  fileName?: string
  fileUrl?: string
  timestamp: Date
  toolCalls?: ToolCall[]
  isStreaming?: boolean
}

export interface ToolCall {
  id: string
  name: string
  input: Record<string, unknown>
  output?: string
  status: 'running' | 'completed' | 'error'
}
```

### Step 3：状态管理（stores/chatStore.ts）

Zustand store，管理 `messages` / `isProcessing` / `sessionId`，提供 `addMessage` / `updateMessage` / `appendToMessage` / `addToolCall` / `updateToolCall` / `setProcessing`。

### Step 4：SSE Hook（hooks/useSSE.ts）

核心逻辑：
1. 构建 `FormData`（message + file + sessionId）
2. `fetch` POST `/api/v1/digital-employee/chat/stream`
3. 读取 `response.body` 可读流，按 `data:` 行解析 SSE
4. 按 `event` 类型分发：`text`/`tool_call`/`tool_result`/`media`/`done`/`error`

> 用原生 `fetch` + `ReadableStream` 而非 `EventSource`，因为要传 POST body。

### Step 5：组件实现

| 组件 | 职责 |
|------|------|
| `ChatWindow` | 布局：Header + MessageList + InputArea |
| `MessageList` | 渲染消息列表，空状态提示，自动滚到底 |
| `MessageItem` | 渲染单条消息：文本/图片/音频/PPT/文件 |
| `InputArea` | 输入框 + 文件上传 + 快捷操作（调研/画图/PPT） |
| `ToolTrace` | 工具调用过程展示（折叠面板 + 状态徽标） |

### Step 6：样式

- 整体 Flex 列布局：Header / Messages / Input 三段
- 用户气泡右、蓝色；AI 气泡左、白色
- 流式光标 `▋` 闪烁
- 工具追踪：步骤序号 + 状态标签 + 折叠的输入输出 JSON

---

## 四、数据流

### 同步流程（简单问答）

```
用户输入 → POST /chat → classifyIntent → AiService.chat() → JSON {content}
```

### 流式流程（深度调研）

```
用户输入 → POST /chat/stream (SSE)
  → StreamingAssistant.start()
  → TokenStream.onNext(token) → SSE event:text
  → LLM 调用 MCP 工具       → SSE event:tool_call
  → McpToolProvider 执行    → SSE event:tool_result
  → 多轮循环...
  → onComplete              → SSE event:done
```

### 文件问答流程

```
上传文件 → /upload 保存 → DocumentTools.parse → 文本
→ 用户问题 + 文本 → answerAboutDocument() → 回答
```

---

## 五、实施顺序（任务分解）

> 按可验证的里程碑推进，每步完成后即检查。

| 阶段 | 内容 | 验证方式 |
|------|------|---------|
| **M1** 后端骨架 | pom.xml + Application + application.yml + health 接口 | `mvn spring-boot:run`，访问 health 返回 200 |
| **M2** LLM 接入 | AiConfig + 同步 chat 接口 | POST /chat 返回 LLM 文本（无 key 时降级提示） |
| **M3** MCP 装配 | McpConfig（原生 McpToolProvider） | 启动无报错，未配置时降级正常 |
| **M4** 文档工具 | DocumentTools + FileStorageService + upload 接口 | 上传 PDF/Word/PPT 返回解析文本 |
| **M5** 媒体工具 | MediaTools（Mock） | 调用返回占位 URL |
| **M6** 核心编排 | DigitalEmployeeService 意图分发 | 各意图路由正确 |
| **M7** 流式 SSE | StreamingAssistant + Controller SSE 接口 | curl 流式接口收到逐 token |
| **M8** 前端骨架 | Vite 项目 + 类型 + Store + SSE Hook | `npm run dev` 启动 |
| **M9** 前端组件 | ChatWindow/MessageList/InputArea/ToolTrace | 端到端聊天通 |
| **M10** 联调 | 前后端联调 + 样式打磨 | 完整功能可用 |

---

## 六、部署配置

### 环境变量

| 变量 | 说明 | 示例 |
|------|------|------|
| `HQAI_AGENT_TOKEN` | HQAI Agent Token（推荐，Bearer 认证） | `sk-ant-xxx` |
| `HQAI_KEY_ID` | HQAI Key ID（X-API-Key，备选） | `key_abc123` |
| `HQAI_SECRET_KEY` | HQAI Secret Key（X-Secret-Key，备选） | `***` |
| `HQAI_MODEL_NAME` | 模型名 | `kimi-k2.6` |
| `MCP_SEARCH_URL` | 搜索 MCP Server | `http://localhost:3000/mcp` |
| `MCP_SEARCH_ENABLED` | 是否启用搜索 MCP | `true` |
| `SEARXNG_ENABLED` | 是否启用 SearXNG 搜索 | `true` |
| `SEARXNG_BASE_URL` | SearXNG 地址 | `http://localhost:18080` |
| `SEARXNG_LANGUAGE` | 搜索语言 | `zh-CN` |
| `SEARXNG_MAX_RESULTS` | 每次搜索返回条数 | `8` |
| `STORAGE_LOCAL_PATH` | 文件存储路径 | `/data/files` |

### Docker Compose（可选）

```yaml
services:
  frontend:
    build: ./frontend
    ports: ["80:80"]
  backend:
    build: ./backend
    ports: ["8080:8080"]
    environment:
      - HQAI_API_KEY=***
      - MCP_SEARCH_ENABLED=true
```

---

## 七、后续扩展点

| 扩展 | 方案 |
|------|------|
| 真实图片生成 | 替换 MediaTools.generateImage()，接入 DALL-E/通义万相/SD |
| 真实 TTS | 替换 MediaTools.textToSpeech()，接入讯飞/Azure/AWS Polly |
| 真实 PPT 生成 | Apache POI 生成 .pptx |
| RAG 向量检索 | EmbeddingModel + EmbeddingStore（Milvus/Qdrant） |
| 多模态理解 | GPT-4V / Qwen-VL |
| 会话持久化 | Redis ChatMemoryStore |
| 用户认证 | Spring Security + JWT |
| 监控埋点 | AOP 拦截 Tool 调用，记录耗时/成功率 |

---

## 八、风险与注意事项

| 风险 | 应对 |
|------|------|
| LangChain4j 1.x API 变动 | 锁定 1.18.0，升级前查 changelog |
| MCP Server 不可用 | `MCP_*_ENABLED=false` 降级，`failIfOneServerFails=false` 容错 |
| HQAI passthrough 协议差异 | OpenAI 兼容；如流式格式不同需适配 `OpenAiStreamingChatModel` |
| 大文件上传超时 | 分片上传或先传 OSS 再传 URL |
| SSE 连接中断 | 前端自动重连，后端超时关闭 |
| LLM 调用超时 | 配置 timeout，工具异步处理 |
| **SSE 中文乱码** | 见下方专项说明 |

---

## 九、SSE 中文编码专项说明（已解决）

### 根因（非应用代码 bug）

公共 demo 端点 `langchain4j.dev/demo/openai/v1` 的**流式响应不支持中文**：
直接 `curl` 抓取该端点的 SSE 原始字节，中文 token 已是 `0x3f`（ASCII `?`）。
而同一端点的**同步**响应中文正常（UTF-8 字节完整）。

因此现象表现为：同步 `/chat` 中文正常，流式 `/chat/stream` 中文乱码。

### 已采取的修复（两层）

1. **SSE 通道 UTF-8 保障**（`SseEvent.java`）：
   - data 用 fastjson2 先序列化为 JSON 字符串，再交 SSE 的 String converter 写出
   - media type 显式带 `charset=UTF-8`（Spring 6.2 SSE converter 默认 UTF-8，双保险）
   - Controller `produces = "text/event-stream;charset=UTF-8"`

2. **demo 端点降级策略**（`DigitalEmployeeService.java`）：
   - 检测到 `hqai.llm.base-url` 为空（即用 demo）时，`syncStreamFallback=true`
   - 流式接口降级为「同步调用 `ChatModel` + 按句切分 + 逐段 SSE 推送」
   - 既保证中文正确，又保留前端流式打字效果

### 切换到真实 LLM

配置 `HQAI_LLM_BASE_URL` + `HQAI_API_KEY` 后，`syncStreamFallback` 自动置 false，
恢复真正的 `StreamingChatModel` token 级流式。无需改代码。
