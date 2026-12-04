import { useCallback, useRef } from 'react'
import { useChatStore, uid } from '../stores/chatStore'
import { splitThink } from '../utils/splitThink'
import type { ChatRequest, SsePayload } from '../types'

/** 从 /files/xxx.ext 提取文件名（供 PPT 卡片展示与下载名）。 */
function extractFileName(url: string): string | undefined {
  try {
    const path = url.split('?')[0]
    const name = path.substring(path.lastIndexOf('/') + 1)
    return name || undefined
  } catch {
    return undefined
  }
}

/**
 * SSE 流式聊天 Hook。
 *
 * <p>用原生 fetch + ReadableStream（而非 EventSource），因为要携带 POST body。
 * 按 SSE 协议逐行解析 {@code event:}/{@code data:}，按事件类型更新 store。
 */
export function useSSE() {
  const {
    addMessage,
    updateMessage,
    addToolCall,
    updateToolCall,
    setProcessing,
    sessionId,
  } = useChatStore()

  // 保存当前 AbortController，用于取消进行中的 SSE
  const abortRef = useRef<AbortController | null>(null)

  /** 取消正在进行的 SSE 请求，并关闭流式标记（避免光标残留）。 */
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
        const resp = await fetch('/api/v1/himate/chat/stream', {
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
        // 累积的原始文本（含 think 标签），每次事件全量重拆出思考与正文
        let raw = ''
        const applySplit = (final: boolean) => {
          const { thinking, content } = splitThink(raw, final)
          updateMessage(assistantId, {
            content,
            thinking: thinking ? [{ id: `${assistantId}-think`, text: thinking }] : [],
          })
        }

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
              if (payload.content) {
                raw += payload.content
                applySplit(false)
              }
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
                  // 保留流式过程中已产生的文本/工具轨迹，仅叠加媒体信息
                  type: (payload.type as 'image' | 'audio' | 'ppt') ?? 'image',
                  fileName: payload.type === 'ppt' ? extractFileName(payload.fileUrl) : undefined,
                })
              }
              break
            case 'done':
              applySplit(true)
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
            // 修复：event 名按事件块独立解析（原实现跨块共享变量，
            // 事件块缺 event: 行时会误用上一个块的事件名）
            const lines = part.split('\n')
            let eventName = 'message'
            const dataLines: string[] = []
            for (const line of lines) {
              if (line.startsWith('event:')) {
                eventName = line.slice(6).trim()
              } else if (line.startsWith('data:')) {
                // SSE 规范：多行 data 用 \n 拼接
                dataLines.push(line.slice(5).replace(/^ /, ''))
              }
            }
            handleEvent(eventName, dataLines.join('\n'))
          }
        }
        // 兜底：流结束时若仍在 streaming，关闭标记并做最终拆分
        applySplit(true)
        updateMessage(assistantId, { isStreaming: false })
      } catch (err) {
        if (err instanceof DOMException && err.name === 'AbortError') {
          // 用户主动取消：关闭流式标记但保留已生成的部分内容，不显示错误
          updateMessage(assistantId, { isStreaming: false })
        } else {
          updateMessage(assistantId, {
            isStreaming: false,
            error: err instanceof Error ? err.message : String(err),
            errorCode: 'INTERNAL',
          })
        }
      } finally {
        abortRef.current = null
        setProcessing(false)
      }
    },
    [
      addMessage,
      updateMessage,
      addToolCall,
      updateToolCall,
      setProcessing,
      sessionId,
    ],
  )

  return { streamChat, abort }
}
