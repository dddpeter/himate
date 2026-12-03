import { useCallback, useRef } from 'react'
import { useChatStore, uid } from '../stores/chatStore'
import type { ChatRequest, SsePayload } from '../types'

/**
 * SSE 流式聊天 Hook。
 *
 * <p>用原生 fetch + ReadableStream（而非 EventSource），因为要携带 POST body。
 * 按 SSE 协议逐行解析 {@code event:}/{@code data:}，按事件类型更新 store。
 */
export function useSSE() {
  const {
    addMessage,
    appendToMessage,
    updateMessage,
    addToolCall,
    updateToolCall,
    setProcessing,
    sessionId,
  } = useChatStore()

  // 保存当前 AbortController，用于取消进行中的 SSE
  const abortRef = useRef<AbortController | null>(null)

  /** 取消正在进行的 SSE 请求 */
  const abort = useCallback(() => {
    if (abortRef.current) {
      abortRef.current.abort()
      abortRef.current = null
    }
  }, [])

  const streamChat = useCallback(
    async (req: ChatRequest) => {
      // 客户端防重入：上一条流未结束时忽略新请求（Hello-Agents 15.6.1）
      if (abortRef.current) {
        console.warn('已有进行中的流式请求，忽略本次提交')
        return
      }
      // 先插入一条空的 assistant 消息，流式 token 逐步追加
      const assistantId = addMessage({
        role: 'assistant',
        content: '',
        isStreaming: true,
        toolCalls: [],
      })
      setProcessing(true)

      // 为每次 SSE 请求创建独立的 AbortController
      const controller = new AbortController()
      abortRef.current = controller

      try {
        const resp = await fetch('/api/v1/comate/chat/stream', {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            Accept: 'text/event-stream',
          },
          body: JSON.stringify({ ...req, sessionId }),
          signal: controller.signal,
        })

        if (!resp.ok || !resp.body) {
          throw new Error(`SSE 连接失败: ${resp.status}`)
        }

        const reader = resp.body.getReader()
        const decoder = new TextDecoder('utf-8')
        let buffer = ''
        let currentEvent = 'message'

        // 完整事件可能跨 chunk，按 \n\n 分割
        const handleEvent = (event: string, data: string) => {
          if (!data) return
          let payload: SsePayload
          try {
            payload = JSON.parse(data) as SsePayload
          } catch {
            return
          }
          switch (event) {
            case 'text':
              if (payload.content) appendToMessage(assistantId, payload.content)
              break
            case 'tool_call': {
              const toolId = payload.id ?? uid()
              addToolCall(assistantId, {
                id: toolId,
                name: payload.name ?? 'unknown',
                input: payload.input ?? '',
                status: 'running',
              })
              break
            }
            case 'tool_result':
              if (payload.id) {
                updateToolCall(assistantId, payload.id, {
                  output: payload.output,
                  status: 'completed',
                })
              }
              break
            case 'media':
              if (payload.fileUrl) {
                updateMessage(assistantId, {
                  fileUrl: payload.fileUrl,
                  type: (payload.type as 'image' | 'audio' | 'ppt') ?? 'image',
                })
              }
              break
            case 'done':
              updateMessage(assistantId, { isStreaming: false })
              break
            case 'error':
              updateMessage(assistantId, {
                isStreaming: false,
                error: payload.message ?? '未知错误',
                errorCode: payload.code ?? 'INTERNAL',
              })
              break
            default:
              break
          }
        }

        while (true) {
          const { done, value } = await reader.read()
          if (done) break
          buffer += decoder.decode(value, { stream: true })

          // 按空行切分完整事件块
          const parts = buffer.split('\n\n')
          buffer = parts.pop() ?? ''
          for (const part of parts) {
          const lines = part.split('\n')
          let dataLines: string[] = []
          for (const line of lines) {
            if (line.startsWith('event:')) {
              currentEvent = line.slice(6).trim()
            } else if (line.startsWith('data:')) {
              // SSE 规范：多行 data 用 \n 拼接
              dataLines.push(line.slice(5).replace(/^ /, ''))
            }
          }
          handleEvent(currentEvent, dataLines.join('\n'))
          currentEvent = 'message'
          }
        }
        // 兜底：流结束时若仍在 streaming，关闭标记
        updateMessage(assistantId, { isStreaming: false })
      } catch (err) {
        if (err instanceof DOMException && err.name === 'AbortError') {
          // 用户主动取消，不显示错误
        } else {
          updateMessage(assistantId, {
            isStreaming: false,
            error: err instanceof Error ? err.message : String(err),
          })
        }
      } finally {
        abortRef.current = null
        setProcessing(false)
      }
    },
    [
      addMessage,
      appendToMessage,
      updateMessage,
      addToolCall,
      updateToolCall,
      setProcessing,
      sessionId,
    ],
  )

  return { streamChat, abort }
}
