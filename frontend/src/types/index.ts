/** 消息角色 */
export type Role = 'user' | 'assistant'

/** 消息内容类型 */
export type MessageType = 'text' | 'file' | 'image' | 'audio' | 'ppt'

/** 工具调用状态 */
export type ToolStatus = 'running' | 'completed' | 'error'

/** 单条工具调用记录 */
export interface ToolCall {
  id: string
  name: string
  input: string
  output?: string
  status: ToolStatus
}

/** 模型思考片段（reasoning 模型 think 标签内内容） */
export interface ThinkingStep {
  id: string
  text: string
}

/** 单轮回复的 token 用量（SSE usage 事件；cachedTokens/contextWindow 服务端拿不到时不带） */
export interface UsageInfo {
  model: string
  inputTokens?: number
  outputTokens?: number
  cachedTokens?: number
  contextWindow?: number
}

/** 聊天消息 */
export interface Message {
  id: string
  role: Role
  type: MessageType
  content: string
  fileName?: string
  fileUrl?: string
  timestamp: number
  toolCalls?: ToolCall[]
  thinking?: ThinkingStep[]
  isStreaming?: boolean
  /** 本轮 token 用量（done 前由 usage 事件写入，气泡头部行尾展示） */
  usage?: UsageInfo
  /** 流式过程中的错误信息 */
  error?: string
  /** 错误码（SESSION_BUSY/FILE_PARSE/UPSTREAM_FAIL/INTERNAL） */
  errorCode?: string
}

/** 模型档案协议 */
export type ModelProtocol = 'openai' | 'anthropic' | 'hqai' | 'demo'

/** 用户自定义模型档案（服务端 SQLite model_providers 表存储） */
export interface ModelProfile {
  id?: string
  name: string
  protocol: ModelProtocol
  baseUrl?: string
  apiKey?: string
  model: string
  maxTokens?: number
  /** 流式开关（默认 true；个别兼容网关不支持时关掉） */
  streaming?: boolean
  /** 推理模型（输出 think/reasoning 内容） */
  reasoning?: boolean
  /** 上下文窗口（token，仅展示） */
  contextWindow?: number
  /** 保存后设为默认 */
  setDefault?: boolean
}

/** 列表接口返回的档案（apiKey 脱敏） */
export interface ModelProfileView {
  id: string
  name: string
  protocol: ModelProtocol
  baseUrl?: string
  model?: string
  maxTokens?: number
  apiKeyMasked?: string
  hasApiKey?: boolean
  isDefault?: boolean
  streaming?: boolean
  reasoning?: boolean
  contextWindow?: number
}

/** OpenAI 兼容端点发现的模型 */
export interface DiscoveredModel {
  id: string
  ownedBy?: string
  contextWindow?: number
}

/** 端点模型发现响应 */
export interface DiscoverResult {
  ok: boolean
  baseUrl?: string
  models?: DiscoveredModel[]
  error?: string
}

/** 模型档案列表响应 */
export interface ModelProfilesResponse {
  profiles: ModelProfileView[]
  defaultId: string
}

/** 同步聊天请求 */
export interface ChatRequest {
  message: string
  sessionId?: string
  filePath?: string
  fileType?: string
  /** 前端生成的用户消息 id（观看端复用同一 id，多窗口合并去重） */
  clientUserMessageId?: string
  /** 前端生成的 assistant 消息 id（用途同上） */
  clientAssistantId?: string
  /** 模型档案 id（空/未知走服务端默认模型） */
  modelId?: string
}

/** 同步聊天响应 */
export interface ChatResponse {
  content: string
  fileUrl?: string
  mediaType?: string
  sessionId: string
}

/** 文件上传响应 */
export interface UploadResponse {
  filePath: string
  fileName: string
  fileType: string
}

/** SSE 事件数据载荷 */
export interface SsePayload {
  content?: string
  id?: string
  name?: string
  input?: string
  output?: string
  type?: string
  fileUrl?: string
  sessionId?: string
  message?: string
  /** 错误事件携带的类型化错误码 */
  code?: string
  /** notice(watching)：发起端用户消息 id 与内容（观看端复用） */
  userMessageId?: string
  userMessage?: string
  /** notice(watching)：发起端 assistant 消息 id（观看端复用） */
  assistantId?: string
  /** usage 事件：本轮 token 用量 */
  model?: string
  inputTokens?: number
  outputTokens?: number
  cachedTokens?: number
  contextWindow?: number
}
