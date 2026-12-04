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
