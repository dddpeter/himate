import { useCallback, useRef } from 'react'
import { flushMessagePushes, useChatStore, uid } from '../stores/chatStore'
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

/** 空回复占位文案（模型无文本产出时兜底展示）。 */
const EMPTY_REPLY = '(回复为空)'

/** 清掉某会话残留的「压缩中」提示（流被掐断、收不到 compacted/failed 时调用）。 */
function clearStaleCompacting(sessionId: string) {
  const current = useChatStore.getState().compactions[sessionId]
  if (current?.type === 'compacting') useChatStore.getState().setCompaction(sessionId, null)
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
    setSessionStreaming,
    setCompaction,
    attachConfirm,
  } = useChatStore()

  // 每会话独立的 AbortController（切走会话不影响后台流，可按会话取消）
  const abortRefs = useRef<Map<string, AbortController>>(new Map())
  // streamChat 的最新引用（供观看模式结束后在回调内部递归重发）
  const streamChatRef = useRef<(req: ChatRequest) => Promise<void>>()

  /** 取消正在进行的 SSE 请求：会话在跑时取消当前会话的流，否则取消所有（兜底）。 */
  const abort = useCallback(() => {
    const current = useChatStore.getState().sessionId
    if (abortRefs.current.has(current)) {
      abortRefs.current.get(current)!.abort()
      abortRefs.current.delete(current)
    } else {
      for (const c of abortRefs.current.values()) c.abort()
      abortRefs.current.clear()
    }
  }, [])

  /**
   * SSE 响应消费：解析事件流并写入 ids.assistantId 指向的消息（路由到会话 sid），
   * 返回是否进入了观看模式。观看模式下 ids.assistantId 由 onWatching 回调创建消息后写入。
   */
  const consumeSSE = async (
    resp: Response,
    sid: string,
    ids: { assistantId: string },
    onWatching?: (payload: SsePayload) => void,
  ): Promise<boolean> => {
    if (!resp.body) return false
    const reader = resp.body.getReader()
    const decoder = new TextDecoder('utf-8')
    let buffer = ''
    // 观看模式标记：notice(watching) 事件置位
    let watching = false
    // 累积的原始文本（含 think 标签），每次事件全量重拆出思考与正文
    let raw = ''
    // 空回复兜底的排除条件：出过错或产出过媒体附件时不算"回复为空"
    let errored = false
    let hasMedia = false
    let hasScene = false
    const applySplit = (final: boolean) => {
      if (!ids.assistantId) return
      const { thinking, content } = splitThink(raw, final)
      updateMessage(ids.assistantId, {
        content,
        thinking: thinking ? [{ id: `${ids.assistantId}-think`, text: thinking }] : [],
      }, sid)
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
          addToolCall(ids.assistantId, {
            id: toolId,
            name: payload.name ?? 'unknown',
            input: payload.input ?? '',
            status: 'running',
          }, sid)
          break
        }
        case 'tool_result':
          if (payload.id) {
            updateToolCall(ids.assistantId, payload.id, {
              output: payload.output,
              status: 'completed',
            }, sid)
          }
          break
        case 'media':
          if (payload.fileUrl) {
            hasMedia = true
            updateMessage(ids.assistantId, {
              fileUrl: payload.fileUrl,
              // 保留流式过程中已产生的文本/工具轨迹，仅叠加媒体信息
              type: (payload.type as 'image' | 'audio' | 'ppt') ?? 'image',
              fileName: payload.type === 'ppt' ? extractFileName(payload.fileUrl) : undefined,
            }, sid)
          }
          break
        case 'scene':
          // 场景卡（PLAN-MEITUAN-COUPON 信封协议）：叠加写入，保留已流文本/工具轨迹；
          // 随消息持久化，刷新/换窗/观看窗口由注册表（scenes/registry）分发渲染
          if (payload.type) {
            hasScene = true
            updateMessage(ids.assistantId, {
              scene: { type: payload.type, data: payload.data ?? {} },
            }, sid)
          }
          break
        case 'usage':
          updateMessage(ids.assistantId, { usage: {
            model: payload.model ?? 'default',
            inputTokens: payload.inputTokens,
            outputTokens: payload.outputTokens,
            cachedTokens: payload.cachedTokens,
            contextWindow: payload.contextWindow,
            contextTokens: payload.contextTokens,
          } }, sid)
          break
        case 'done':
          applySplit(true)
          updateMessage(ids.assistantId, { isStreaming: false }, sid)
          break
        case 'notice':
          if (payload.type === 'watching') {
            watching = true
            onWatching?.(payload)
          } else if (payload.type === 'compacting' || payload.type === 'compacted'
              || payload.type === 'compaction_failed') {
            // 上下文自动压缩进度：顶栏提示（不落消息体）
            setCompaction(sid, {
              type: payload.type,
              messageCount: payload.messageCount,
              estTokens: payload.estTokens,
              keptCount: payload.keptCount,
              estTokensAfter: payload.estTokensAfter,
              checkpointSeq: payload.checkpointSeq,
            })
          }
          break
        case 'confirm_required':
          // 危险操作确认：挂到该会话正在运行的工具调用上，卡片里出现允许/拒绝按钮。
          // 同一会话同一时刻只有一个工具在执行，所以按"最新的 running 调用"定位
          if (payload.confirmId) {
            attachConfirm(sid, {
              confirmId: payload.confirmId,
              description: payload.description ?? '',
              kind: payload.kind ?? 'shell',
            })
          }
          break
        case 'error':
          errored = true
          updateMessage(ids.assistantId, {
            isStreaming: false,
            error: payload.message ?? '未知错误',
            errorCode: payload.code ?? 'INTERNAL',
          }, sid)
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
    if (ids.assistantId) {
      // 空回复兜底：模型没有产出任何文本（且无媒体附件/错误块）时显示占位文案
      updateMessage(ids.assistantId, { isStreaming: false }, sid)
      if (!raw.trim() && !errored && !hasMedia && !hasScene) {
        updateMessage(ids.assistantId, { content: EMPTY_REPLY }, sid)
      }
    }
    // 终态立即推服务端：常驻 600ms 防抖可能因切会话/刷新丢失，导致库里留下流式中间态
    flushMessagePushes()
    // 流结束仍停在「压缩中」= 进度事件丢了（超时/断开），不留悬挂提示
    clearStaleCompacting(sid)
    return watching
  }

  /** 观看另一窗口/浏览器正在运行的会话流（自动接入，不占会话锁）。
   *  消息 id 复用发起端的（notice 事件携带），多窗口合并时天然去重。 */
  const watchSession = useCallback(
    async (targetSessionId: string) => {
      if (abortRefs.current.has(targetSessionId)) return // 该会话已有流在跑
      const controller = new AbortController()
      abortRefs.current.set(targetSessionId, controller)
      // assistantId 由 notice 事件创建消息后回填
      const ids = { assistantId: '' }
      try {
        const resp = await fetch('/api/v1/himate/chat/stream/join', {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            Accept: 'text/event-stream',
          },
          body: JSON.stringify({ sessionId: targetSessionId }),
          signal: controller.signal,
        })
        if (!resp.ok || !resp.body) {
          throw new Error(`SSE 连接失败: ${resp.status}`)
        }
        await consumeSSE(resp, targetSessionId, ids, (payload) => {
          // 复用发起端消息 id 建立本地气泡（id 相同 → 多窗口消息合并去重）
          if (payload.userMessageId && payload.userMessage) {
            addMessage({
              id: payload.userMessageId,
              role: 'user',
              content: payload.userMessage,
              type: 'text',
            }, targetSessionId)
          }
          ids.assistantId = payload.assistantId || `watch-a-${Date.now()}`
          addMessage({
            id: ids.assistantId,
            role: 'assistant',
            content: '',
            isStreaming: true,
            toolCalls: [],
          }, targetSessionId)
        })
      } catch (err) {
        if (!(err instanceof DOMException && err.name === 'AbortError') && ids.assistantId) {
          updateMessage(ids.assistantId, { isStreaming: false }, targetSessionId)
        }
        clearStaleCompacting(targetSessionId)
      } finally {
        if (abortRefs.current.get(targetSessionId) === controller) {
          abortRefs.current.delete(targetSessionId)
        }
      }
    },
    [addMessage, updateMessage, addToolCall, updateToolCall],
  )

  const streamChat = useCallback(
    async (req: ChatRequest) => {
      // 发起时刻的会话固化：后续即使用户切走，流与消息仍归属该会话（闭包快照）
      const sid = useChatStore.getState().sessionId
      // steer 模式：该会话已有流在进行时打断它，新消息立即接管（而非忽略本次提交）
      const existing = abortRefs.current.get(sid)
      if (existing) {
        existing.abort()
        abortRefs.current.delete(sid)
      }
      // assistant 消息 id 生成后随请求上报（供观看端复用）
      const assistantId = uid()
      addMessage({
        id: assistantId,
        role: 'assistant',
        content: '',
        isStreaming: true,
        toolCalls: [],
      }, sid)
      setProcessing(true)
      setSessionStreaming(sid, true)

      // 为每次 SSE 请求创建独立的 AbortController
      const controller = new AbortController()
      abortRefs.current.set(sid, controller)

      let watching = false
      try {
        const resp = await fetch('/api/v1/himate/chat/stream', {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            Accept: 'text/event-stream',
          },
          body: JSON.stringify({ ...req, sessionId: sid, clientAssistantId: assistantId }),
          signal: controller.signal,
        })

        if (!resp.ok || !resp.body) {
          throw new Error(`SSE 连接失败: ${resp.status}`)
        }

        watching = await consumeSSE(resp, sid, { assistantId })
        // 观看模式结束：自动重发被挡下的原消息（排队语义；重发不会再带出本消息的重复用户气泡）
        if (watching) {
          void streamChatRef.current?.(req)
        }
      } catch (err) {
        if (err instanceof DOMException && err.name === 'AbortError') {
          // 用户主动取消：关闭流式标记但保留已生成的部分内容，不显示错误
          updateMessage(assistantId, { isStreaming: false }, sid)
        } else {
          updateMessage(assistantId, {
            isStreaming: false,
            error: err instanceof Error ? err.message : String(err),
            errorCode: 'INTERNAL',
          }, sid)
        }
      } finally {
        // 所有权校验：仅当本流仍是该会话的当前流时才清复位标记，
        // 防止被 steer 打断的旧流在异步 catch 后把新流的处理状态误关
        if (abortRefs.current.get(sid) === controller) {
          abortRefs.current.delete(sid)
          setProcessing(false)
          setSessionStreaming(sid, false)
          clearStaleCompacting(sid)
          // 首轮对话结束，尝试把自动兜底标题升级为 LLM 语义化标题（内部有去重与守卫）
          if (!watching) useChatStore.getState().upgradeSessionTitle(sid)
        }
      }
    },
    [
      addMessage,
      updateMessage,
      setProcessing,
      setSessionStreaming,
    ],
  )

  streamChatRef.current = streamChat
  return { streamChat, watchSession, abort }
}
