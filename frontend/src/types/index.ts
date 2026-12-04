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
  /** 流式过程中的错误信息 */
  error?: string
  /** 错误码（SESSION_BUSY/FILE_PARSE/UPSTREAM_FAIL/INTERNAL） */
  errorCode?: string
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
}
