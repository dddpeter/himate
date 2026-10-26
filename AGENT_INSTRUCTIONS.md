# 数字员工（Digital Employee）编程 Agent 执行指令

> 项目路径：`/works/workspace/ai/chat-demo`
> 技术栈：Spring Boot 3 + LangChain4j + MCP Client + React 18 + TypeScript + Vite

---

## 任务概述

实现一个数字员工系统，支持：
1. 通用文本对话
2. 文档问答（PDF/Word/PPT 上传解析）
3. 深度调研（多轮网络搜索，基于 MCP）
4. 媒体生成（图片/音频/PPT，当前 Mock）

---

## 第一步：创建项目结构

```bash
mkdir -p /works/workspace/ai/chat-demo/{backend/{src/main/{java/com/example/digitalemployee/{config,controller,service,tools,mcp,model},resources},frontend/{src/{api,components/{Chat,FileUpload,Media},hooks,stores,types},public}}
```

---

## 第二步：后端实现

### 2.1 pom.xml

创建 `/works/workspace/ai/chat-demo/backend/pom.xml`，包含以下依赖：

- spring-boot-starter-web (3.2.0)
- spring-boot-starter-data-redis (3.2.0)
- langchain4j (0.35.0)
- langchain4j-open-ai (0.35.0)
- mcp + mcp-spring-webflux (0.8.0)
- pdfbox (3.0.1)
- poi-ooxml (5.2.5)
- lombok
- fastjson2 (2.0.43)

### 2.2 application.yml

创建 `/works/workspace/ai/chat-demo/backend/src/main/resources/application.yml`：

```yaml
server:
  port: 8080

spring:
  servlet:
    multipart:
      max-file-size: 100MB
      max-request-size: 100MB

hqai:
  llm:
    base-url: ${HQAI_LLM_BASE_URL:https://hqai-uat.e-hqins.com/api/v1/ai/chat/passthrough}
    api-key: ${HQAI_API_KEY:}
    model-name: ${HQAI_MODEL_NAME:kimi-k2.6}
    timeout: 120s

mcp:
  servers:
    search:
      url: ${MCP_SEARCH_URL:http://localhost:3000/sse}
      enabled: true
    database:
      url: ${MCP_DATABASE_URL:http://localhost:3001/sse}
      enabled: false

storage:
  type: local
  local-path: /data/files
```

### 2.3 主应用类

创建 `DigitalEmployeeApplication.java`：

```java
package com.example.digitalemployee;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;

@EnableAsync
@SpringBootApplication
public class DigitalEmployeeApplication {
    public static void main(String[] args) {
        SpringApplication.run(DigitalEmployeeApplication.class, args);
    }
}
```

### 2.4 AiConfig.java

创建 `config/AiConfig.java`，配置 4 个 Bean：

1. **ChatLanguageModel** — 同步 LLM，使用 OpenAiChatModel 连接 HQAI
2. **StreamingChatLanguageModel** — 流式 LLM，使用 OpenAiStreamingChatModel
3. **McpClient searchMcpClient** — 搜索 MCP Server 客户端（HttpClientSseClientTransport）
4. **McpClient databaseMcpClient** — 数据库 MCP Server 客户端（可选）

关键参数：base-url, api-key, model-name, timeout

### 2.5 模型类

创建 `model/` 包下的 3 个类：

**ChatRequest.java**
```java
@Data @Builder
public class ChatRequest {
    private String message;
    private MultipartFile file;
    private String sessionId;
}
```

**ChatResponse.java**
```java
@Data @Builder
public class ChatResponse {
    private String type;      // text / media / error
    private String content;
    private String mediaUrl;
    private String mediaType;
    
    public static ChatResponse text(String content) { ... }
    public static ChatResponse media(String mediaType, String url) { ... }
    public static ChatResponse error(String message) { ... }
}
```

**Intent.java**
```java
@Data @Builder
public class Intent {
    private IntentType type;
    private Map<String, Object> data;
    
    public enum IntentType {
        SIMPLE_CHAT, FILE_QA, RESEARCH, CONTENT_CREATION, MEDIA_GENERATION
    }
}
```

### 2.6 McpToolFactory.java

创建 `mcp/McpToolFactory.java`：

核心功能：
1. 注入 `McpClient searchMcpClient` 和 `McpClient databaseMcpClient`
2. `createMcpTools()` 方法：
   - 调用 `client.listTools()` 获取 MCP 工具列表
   - 将每个 MCP Tool 包装为 `McpToolAdapter`（实现 LangChain4j Tool 接口）
   - 返回工具列表

**McpToolAdapter** 内部类：
- `getName()` → `prefix + "_" + mcpTool.getName()`
- `getDescription()` → `mcpTool.getDescription()`
- `getParameters()` → 转换 MCP JsonSchema 为 ToolParameters
- `execute()` → 构建 `CallToolRequest` → 调用 `mcpClient.callTool()` → 提取文本内容返回

### 2.7 DocumentTools.java

创建 `tools/DocumentTools.java`：

| 方法 | 注解 | 功能 |
|------|------|------|
| `parseDocument(String filePath, String fileType)` | @Tool | 统一入口，按类型分发到具体解析方法 |
| `parsePdf(String filePath)` | @Tool | 使用 PDFBox 解析 PDF |
| `parseWord(String filePath)` | @Tool | 使用 POI XWPF 解析 Word |
| `parsePpt(String filePath)` | @Tool | 使用 POI XSLF 解析 PPT |
| `saveUploadedFile(MultipartFile file)` | @Tool | 保存文件到本地存储，返回路径 |
| `getFileExtension(String filename)` | @Tool | 获取文件扩展名 |

### 2.8 MediaTools.java

创建 `tools/MediaTools.java`：

| 方法 | 注解 | 功能 |
|------|------|------|
| `generateImage(String description, String style)` | @Tool | 生成图片（当前 Mock，返回示例 URL） |
| `textToSpeech(String text, String voiceType)` | @Tool | 文本转语音（当前 Mock） |
| `generatePpt(String topic, String outlineJson)` | @Tool | 生成 PPT（当前 Mock） |

### 2.9 FileStorageService.java

创建 `tools/FileStorageService.java`：

- `store(MultipartFile file)` — 存储上传的文件
- `store(byte[] data, String extension)` — 存储生成的数据
- `getUrl(String path)` — 获取可访问的 URL

当前实现：本地存储到 `/data/files`，后续扩展 OSS。

### 2.10 AiService 接口

创建 `service/DigitalEmployeeAssistant.java`：

```java
public interface DigitalEmployeeAssistant {
    
    @SystemMessage("你是数字员工助手小智...")
    String chat(@UserMessage String message);
    
    @SystemMessage("你是文档分析专家...")
    String answerAboutDocument(@UserMessage String question, @V("documentContent") String documentContent);
    
    @SystemMessage("你是专业调研分析师...")
    String research(@UserMessage String topic);
    
    @SystemMessage("你是内容创作专家...")
    String createContent(@UserMessage String request);
}
```

创建 `service/StreamingAssistant.java`：

```java
public interface StreamingAssistant {
    @SystemMessage("你是数字员工助手小智...")
    TokenStream chat(@UserMessage String message);
}
```

### 2.11 DigitalEmployeeService.java

创建 `service/DigitalEmployeeService.java`，核心编排逻辑：

**字段注入：**
- ChatLanguageModel chatModel
- StreamingChatLanguageModel streamingModel
- DocumentTools documentTools
- MediaTools mediaTools
- McpToolFactory mcpToolFactory
- Map<String, ChatMemory> sessionMemories（会话记忆缓存）

**chat(ChatRequest) 方法：**
1. 获取或创建会话记忆（MessageWindowChatMemory，20条）
2. `classifyIntent(request)` 意图识别：
   - 有文件 → FILE_QA
   - 包含"调研/研究/分析" → RESEARCH
   - 包含"生成图片/画" → MEDIA_GENERATION(image)
   - 包含"语音/朗读" → MEDIA_GENERATION(audio)
   - 包含"ppt/演示文稿" → MEDIA_GENERATION(ppt)
   - 包含"创作/写" → CONTENT_CREATION
   - 默认 → SIMPLE_CHAT
3. 根据意图路由到对应处理方法

**chatStream(ChatRequest, SseEmitter) 方法：**
1. 构建完整消息（如有文件先解析）
2. 创建 StreamingAssistant（注入 streamingModel + memory + allTools）
3. 调用 `assistant.chat(fullMessage)` 获取 TokenStream
4. 订阅事件：
   - `onNext(token)` → SSE event:text
   - `onComplete` → SSE event:done
   - `onError` → SSE event:error

**各意图处理方法：**

| 方法 | 实现 |
|------|------|
| `handleSimpleChat` | AiServices.create(ChatAssistant).chat() |
| `handleFileQa` | saveUploadedFile → parseDocument → answerAboutDocument() |
| `handleResearch` | AiServices.builder + mcpTools → research() |
| `handleContentCreation` | AiServices.builder + mediaTools → createContent() |
| `handleMediaGeneration` | 直接调用 mediaTools 对应方法 |

### 2.12 DigitalEmployeeController.java

创建 `controller/DigitalEmployeeController.java`：

| 接口 | 方法 | 说明 |
|------|------|------|
| POST `/api/v1/digital-employee/chat` | 同步聊天 | 参数：message, file(可选), sessionId(可选) |
| POST `/api/v1/digital-employee/chat/stream` | 流式聊天 |  produces = text/event-stream，返回 SseEmitter |
| POST `/api/v1/digital-employee/research` | 深度调研 | 接收 JSON {topic, sessionId} |
| GET `/api/v1/digital-employee/health` | 健康检查 | 返回 {status: UP} |

---

## 第三步：前端实现

### 3.1 初始化项目

```bash
cd /works/workspace/ai/chat-demo/frontend
npm create vite@latest . -- --template react-ts
npm install zustand axios dayjs
```

### 3.2 vite.config.ts

```typescript
export default defineConfig({
  plugins: [react()],
  server: {
    port: 3000,
    proxy: {
      '/api': { target: 'http://localhost:8080', changeOrigin: true }
    }
  }
})
```

### 3.3 types/index.ts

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
  input: Record<string, any>
  output?: string
  status: 'running' | 'completed' | 'error'
}
```

### 3.4 stores/chatStore.ts

使用 Zustand 创建 store：

**State：**
- messages: Message[]
- isProcessing: boolean
- sessionId: string

**Actions：**
- addMessage(message)
- updateMessage(id, updates)
- appendToMessage(id, content)
- setProcessing(processing)
- addToolCall(messageId, toolCall)
- updateToolCall(messageId, toolCallId, updates)
- clearMessages()

### 3.5 hooks/useSSE.ts

自定义 Hook，处理 SSE 流式通信：

**sendMessage(content, file?) 流程：**
1. setProcessing(true)
2. 添加用户消息到 store
3. 创建 AI 消息占位（isStreaming: true）
4. 构建 FormData，POST 到 `/api/v1/digital-employee/chat/stream`
5. 读取 response.body 流，按行解析 SSE：
   - `event:text` → appendToMessage
   - `event:tool_call` → addToolCall
   - `event:tool_result` → updateToolCall
   - `event:media` → updateMessage(type, fileUrl)
   - `event:done` → updateMessage(isStreaming: false)
   - `event:error` → updateMessage(content: 错误信息)
6. setProcessing(false)

### 3.6 组件实现

**ChatWindow.tsx**
- 布局：Header（标题 + 清空按钮）+ MessageList + InputArea
- 自动滚动到底部

**MessageList.tsx**
- 渲染消息列表
- 空状态：显示功能介绍

**MessageItem.tsx**
- 根据 message.type 渲染不同内容：
  - text：文本 + 流式光标
  - image：图片 + 下载链接
  - audio：audio 播放器
  - ppt：PPT 图标 + 下载链接
  - file：文件图标 + 文件名
- 工具调用追踪（可折叠）

**InputArea.tsx**
- 文本输入框（支持 Enter 发送，Shift+Enter 换行）
- 文件上传按钮（支持 .pdf/.doc/.docx/.ppt/.pptx/.jpg/.png）
- 快捷操作按钮（深度调研/生成图片/生成PPT/文本转语音）

**ToolTrace.tsx**
- 展示工具调用步骤
- 每步显示：步骤编号、工具名、状态（执行中/完成/错误）、输入输出 JSON

### 3.7 样式文件

创建以下 CSS 文件：
- `ChatWindow.css` — 整体布局
- `MessageItem.css` — 消息气泡样式
- `InputArea.css` — 输入区域样式
- `ToolTrace.css` — 工具追踪样式

关键样式：
- 消息气泡：用户右侧蓝色，AI 左侧白色
- 流式光标：`▋` 闪烁动画
- 响应式：最大宽度 1200px，居中

---

## 第四步：验证清单

完成后验证以下功能：

- [ ] 后端启动成功，无报错
- [ ] 前端启动成功，能访问 http://localhost:3000
- [ ] 简单文本对话正常
- [ ] 文件上传 + 问答正常（PDF/Word/PPT）
- [ ] 流式响应正常（能看到逐字输出）
- [ ] 深度调研能触发多轮搜索（查看工具调用追踪）
- [ ] 媒体生成返回 Mock URL
- [ ] 清空对话功能正常

---

## 注意事项

1. **LangChain4j 版本锁定 0.35.0**，不要随意升级
2. **MCP Server 地址**通过环境变量配置，默认 `http://localhost:3000/sse`
3. **HQAI API Key** 通过环境变量 `HQAI_API_KEY` 配置
4. **文件存储路径**默认 `/data/files`，确保目录存在且有写权限
5. **SSE 解析**注意处理 `event:` 和 `data:` 行的对应关系
6. **会话记忆**使用 MessageWindowChatMemory，限制 20 条防止上下文溢出

---

## 文件清单

后端（12 个文件）：
1. `backend/pom.xml`
2. `backend/src/main/resources/application.yml`
3. `backend/src/main/java/com/example/digitalemployee/DigitalEmployeeApplication.java`
4. `backend/src/main/java/com/example/digitalemployee/config/AiConfig.java`
5. `backend/src/main/java/com/example/digitalemployee/model/ChatRequest.java`
6. `backend/src/main/java/com/example/digitalemployee/model/ChatResponse.java`
7. `backend/src/main/java/com/example/digitalemployee/model/Intent.java`
8. `backend/src/main/java/com/example/digitalemployee/mcp/McpToolFactory.java`
9. `backend/src/main/java/com/example/digitalemployee/tools/DocumentTools.java`
10. `backend/src/main/java/com/example/digitalemployee/tools/MediaTools.java`
11. `backend/src/main/java/com/example/digitalemployee/tools/FileStorageService.java`
12. `backend/src/main/java/com/example/digitalemployee/service/DigitalEmployeeAssistant.java`
13. `backend/src/main/java/com/example/digitalemployee/service/StreamingAssistant.java`
14. `backend/src/main/java/com/example/digitalemployee/service/DigitalEmployeeService.java`
15. `backend/src/main/java/com/example/digitalemployee/controller/DigitalEmployeeController.java`

前端（15 个文件）：
1. `frontend/package.json`
2. `frontend/vite.config.ts`
3. `frontend/tsconfig.json`
4. `frontend/tsconfig.node.json`
5. `frontend/index.html`
6. `frontend/src/main.tsx`
7. `frontend/src/App.tsx`
8. `frontend/src/types/index.ts`
9. `frontend/src/stores/chatStore.ts`
10. `frontend/src/hooks/useSSE.ts`
11. `frontend/src/components/Chat/ChatWindow.tsx`
12. `frontend/src/components/Chat/MessageList.tsx`
13. `frontend/src/components/Chat/MessageItem.tsx`
14. `frontend/src/components/Chat/InputArea.tsx`
15. `frontend/src/components/Chat/ToolTrace.tsx`
16. `frontend/src/components/Chat/ChatWindow.css`
17. `frontend/src/components/Chat/MessageItem.css`
18. `frontend/src/components/Chat/InputArea.css`
19. `frontend/src/components/Chat/ToolTrace.css`
