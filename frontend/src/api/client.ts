import axios from 'axios'
import type { ChatRequest, ChatResponse, UploadResponse } from '../types'

/** axios 实例：基址走 Vite 代理（/api → http://localhost:8080） */
const http = axios.create({
  baseURL: '/api/v1/himate',
  timeout: 120_000,
})

/** 统一错误信息提取：优先服务端 {error:"..."} 结构，回退 HTTP 状态/网络描述。 */
http.interceptors.response.use(
  (resp) => resp,
  (err) => {
    const serverMsg = err?.response?.data?.error
    if (serverMsg) {
      err.message = serverMsg
    } else if (err?.code === 'ECONNABORTED') {
      err.message = '请求超时'
    } else if (!err?.response) {
      err.message = '无法连接服务'
    }
    return Promise.reject(err)
  },
)

/** 同步聊天 */
export async function chat(req: ChatRequest): Promise<ChatResponse> {
  const { data } = await http.post<ChatResponse>('/chat', req)
  return data
}

/** 文件上传 */
export async function uploadFile(file: File): Promise<UploadResponse> {
  const form = new FormData()
  form.append('file', file)
  const { data } = await http.post<UploadResponse>('/upload', form, {
    headers: { 'Content-Type': 'multipart/form-data' },
    timeout: 180_000,
  })
  return data
}

/** 删除会话（清服务端记忆 + 持久化文件）；失败静默（会话仍可从前端移除） */
export async function deleteSession(sessionId: string): Promise<void> {
  try {
    await http.delete(`/sessions/${sessionId}`)
  } catch { /* ignore */ }
}

/** 健康检查 */
export async function health(): Promise<boolean> {
  try {
    const { status } = await http.get('/health')
    return status === 200
  } catch {
    return false
  }
}

export interface ActiveStream {
  sessionId: string
  startedAt: number
  userMessage: string
}

/** 当前正在流式输出的会话列表（跨浏览器"聊天中"动效与自动接入）；失败返回空 */
export async function fetchActiveStreams(): Promise<ActiveStream[]> {
  try {
    const { data } = await http.get<ActiveStream[]>('/chat/streams/active')
    return Array.isArray(data) ? data : []
  } catch {
    return []
  }
}

/** 拉取会话消息的服务端副本；失败返回 null（保持本地数据） */
export async function fetchSessionMessages(sessionId: string): Promise<unknown[] | null> {
  try {
    const { data } = await http.get<{ messages: unknown[] }>(`/sessions/${sessionId}/messages`)
    return Array.isArray(data.messages) ? data.messages : []
  } catch {
    return null
  }
}

/** 全量保存会话消息的服务端副本（防抖推送；失败静默，本地仍是主存储） */
export async function pushSessionMessages(sessionId: string, messages: unknown[]): Promise<void> {
  try {
    await http.put(`/sessions/${sessionId}/messages`, { messages })
  } catch { /* ignore */ }
}

export interface SessionMetaDto {
  id: string
  title: string
  created_at: number
  updated_at: number
}

/** 服务端历史会话列表（SQLite）；失败返回空 */
export async function fetchServerSessions(): Promise<SessionMetaDto[]> {
  try {
    const { data } = await http.get<{ sessions: SessionMetaDto[] }>('/sessions')
    return Array.isArray(data.sessions) ? data.sessions : []
  } catch {
    return []
  }
}

/** 新增/更新会话元数据（失败静默） */
export async function putSessionMeta(
  sessionId: string,
  title: string,
  updatedAt: number,
  createdAt: number = updatedAt,
): Promise<void> {
  try {
    await http.put(`/sessions/${sessionId}`, { title, updatedAt, createdAt })
  } catch { /* ignore */ }
}

/** 读取键值配置；失败返回 null */
export async function getConfig(key: string): Promise<string | null> {
  try {
    const { data } = await http.get<{ value: string }>(`/config/${key}`)
    return data.value || null
  } catch {
    return null
  }
}

/** 写入键值配置（失败静默） */
export async function putConfig(key: string, value: string): Promise<void> {
  try {
    await http.put(`/config/${key}`, { value })
  } catch { /* ignore */ }
}
