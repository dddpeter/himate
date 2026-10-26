import axios from 'axios'
import type { ChatRequest, ChatResponse, UploadResponse } from '../types'

/** axios 实例：基址走 Vite 代理（/api → http://localhost:8080） */
const http = axios.create({
  baseURL: '/api/v1/digital-employee',
  timeout: 120_000,
})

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
