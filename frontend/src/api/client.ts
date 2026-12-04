import axios from 'axios'
import type { ChatRequest, ChatResponse, DiscoverResult, MemoryFileState, ModelProfile, ModelProfilesResponse, SharedMemoriesResponse, SharedMemoryConfig, SharedMemoryConfigInput, SharedMemoryConfigResult, UploadResponse } from '../types'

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

// ==================== 模型档案 ====================

/** 档案列表（apiKey 脱敏 + 默认档案标注）；失败返回 null（UI 降级为仅"默认模型"） */
export async function fetchModelProfiles(): Promise<ModelProfilesResponse | null> {
  try {
    const { data } = await http.get<ModelProfilesResponse>('/model-profiles')
    return Array.isArray(data?.profiles) ? data : { profiles: [], defaultId: '' }
  } catch {
    return null
  }
}

/** 新增/更新档案；失败抛错（错误信息已由拦截器提取）。apiKey 留空时保留原值（更新语义）。 */
export async function saveModelProfile(profile: ModelProfile, setDefault = false): Promise<string> {
  const { data } = await http.post<{ status: string; id: string }>('/model-profiles', {
    ...profile,
    apiKey: profile.apiKey || undefined,
    setDefault,
  })
  return data.id
}

/** 删除档案；失败静默 */
export async function deleteModelProfile(id: string): Promise<void> {
  try {
    await http.delete(`/model-profiles/${id}`)
  } catch { /* ignore */ }
}

export interface ModelTestResult {
  ok: boolean
  reply?: string
  error?: string
}

/** 档案连通性测试（最小请求，15s 服务端超时） */
export async function testModelProfile(profile: ModelProfile): Promise<ModelTestResult> {
  const { data } = await http.post<ModelTestResult>('/model-profiles/test', profile)
  return data
}

// ==================== OpenAI 兼容端点模型发现（后端代理） ====================

/** 从用户填写的 OpenAI 兼容端点拉取模型清单；网络/HTTP 错误返回 ok:false */
export async function discoverEndpointModels(baseUrl: string, apiKey: string): Promise<DiscoverResult> {
  try {
    const { data } = await http.post<DiscoverResult>('/model-catalog/discover', { baseUrl, apiKey }, {
      timeout: 30_000,
    })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '发现请求失败' }
  }
}


// ==================== 记忆管理 ====================

type MemoryFileKind = 'user-profile' | 'longterm'

/** 读取本机记忆文件（USER.md / MEMORY.md）；失败返回 null（UI 显示加载失败） */
export async function fetchMemoryFile(file: MemoryFileKind): Promise<MemoryFileState | null> {
  try {
    const { data } = await http.get<MemoryFileState>(`/memory/${file}`)
    return data
  } catch {
    return null
  }
}

/** 保存本机记忆文件（整体覆盖写）；不抛错，ok:false 时携带服务端原因（如超上限） */
export async function saveMemoryFile(
  file: MemoryFileKind,
  content: string,
): Promise<{ ok: boolean; error?: string; bytes?: number }> {
  try {
    const { data } = await http.put<{ ok: boolean; error?: string; bytes?: number }>(`/memory/${file}`, { content })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '保存失败' }
  }
}

/** 共享记忆检索（query 为空只取启用状态）；失败返回 null */
export async function searchSharedMemories(query: string, limit = 8): Promise<SharedMemoriesResponse | null> {
  try {
    const { data } = await http.get<SharedMemoriesResponse>('/memories', {
      params: { query, limit },
    })
    return data
  } catch {
    return null
  }
}

/** 删除一条共享记忆；契约未实测，失败时 ok:false + 服务端原因（降级只读） */
export async function deleteSharedMemory(uri: string): Promise<{ ok: boolean; error?: string }> {
  try {
    const { data } = await http.delete<{ ok: boolean; error?: string }>('/memories', {
      params: { uri },
    })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '删除失败' }
  }
}

/** 读取共享记忆连接配置（回显用；失败返回 null） */
export async function fetchSharedMemoryConfig(): Promise<SharedMemoryConfig | null> {
  try {
    const { data } = await http.get<SharedMemoryConfig>('/memory/shared/config')
    return data
  } catch {
    return null
  }
}

/** 保存共享记忆配置（直接落库生效，不做连通验证）；不抛错 */
export async function saveSharedMemoryConfig(
  input: SharedMemoryConfigInput,
): Promise<SharedMemoryConfigResult> {
  try {
    const { data } = await http.put<SharedMemoryConfigResult>('/memory/shared/config', input)
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '保存失败' }
  }
}

/** 只验证共享记忆连通性（不保存）；不抛错 */
export async function testSharedMemory(
  input: SharedMemoryConfigInput,
): Promise<SharedMemoryConfigResult> {
  try {
    const { data } = await http.post<SharedMemoryConfigResult>('/memory/shared/config/test', input)
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '连接测试失败' }
  }
}
