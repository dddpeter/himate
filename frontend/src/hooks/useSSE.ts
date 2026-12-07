import { useCallback, useRef } from 'react'
import { flushMessagePushes, useChatStore, uid } from '../stores/chatStore'
import { cancelSessionStream, fetchActiveStreams } from '../api/client'
import { splitThink } from '../utils/splitThink'
import type { ChatRequest, Message, SsePayload } from '../types'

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
    appendTimelineSegment,
    appendTimelineThinking,
    mergeSkillsLoaded,
    setProcessing,
    setSessionStreaming,
    setCompaction,
    attachConfirm,
    dropMessage,
    consumeInterjection,
  } = useChatStore()

  // 每会话独立的 AbortController（切走会话不影响后台流，可按会话取消）
  const abortRefs = useRef<Map<string, AbortController>>(new Map())
  // 停止后排队重发的令牌：同会话新一轮排队取代旧轮，旧循环自检令牌不符即退出，绝不双发
  const busyRetryTokens = useRef<Map<string, number>>(new Map())
  // 排队中的待重发请求：同会话新一轮排队进来时**合并消息文本**（而非取代丢弃），
  // 收尾完成后一次发出，旧消息不蒸发
  const pendingRetryReqs = useRef<Map<string, ChatRequest>>(new Map())
  // 观看模式排队重发次数：按消息（clientAssistantId）计数而非会话——同会话第二条消息
  // 排队时与第一条互不干扰（重试预算与 90 秒窗各自独立，不再互踩）；超过上限则提示用户
  const watchRetries = useRef<Map<string, number>>(new Map())
  // streamChat 的最新引用（供观看模式结束后在回调内部重发）
  const streamChatRef = useRef<(req: ChatRequest, targetSid?: string) => Promise<void>>()

  /** 取消正在进行的 SSE 请求：会话在跑时取消当前会话的流，否则取消所有（兜底）。
   *  只 abort 不摘 map——所有权清理由 streamChat/watchSession 的 finally 负责，
   *  提前摘除会让 finally 的所有权校验失败、busy 计数永远减不回去（会话永久「生成中」）。 */
  const abort = useCallback(() => {
    const current = useChatStore.getState().sessionId
    const c = abortRefs.current.get(current)
    // 只取消当前会话：无 controller 时的全量兜底会在场景页卸载重建后误杀后台会话流
    if (c) {
      c.abort()
    }
    // 服务端同步取消：脱离 hub 订阅（幂等，无流时空操作）。底层生成继续至自然结束、
    // 锁保留到收尾器释放——取消期间的新请求撞锁会接入观看、流结束后由前端排队重发
    void cancelSessionStream(current)
    // 记录「用户已叫停」：该会话旧活跃流不再驱动侧栏 spinner / 顶栏「正在思考」
    // （后端余热生成是设计内行为，但 UI 不该跟着转）；新起的流 startedAt 更晚，自动恢复显示
    useChatStore.getState().dismissStream(current)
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
    isAborted?: () => boolean,
    onBusyStopped?: () => void,
  ): Promise<boolean> => {
    if (!resp.body) return false
    const reader = resp.body.getReader()
    const decoder = new TextDecoder('utf-8')
    let buffer = ''
    // 观看模式标记：notice(watching) 事件置位
    let watching = false
    // 累积的原始文本（含 think 标签），每次事件全量重拆出思考与正文
    let raw = ''
    // 原生思考流（thinking SSE 事件，推理模型 reasoning 通道）：与 <think> 内联拆分并列展示
    let nativeThinking = ''
    // 已喂给时间线的 <think> 内联思考文本（splitThink 前缀稳定，长度差即本次增量）
    let prevThink = ''
    // 空回复兜底的排除条件：出过错或产出过媒体附件时不算"回复为空"
    let errored = false
    let hasMedia = false
    let hasScene = false
    const applySplit = (final: boolean) => {
      if (!ids.assistantId) return
      const { thinking, content } = splitThink(raw, final)
      // 内联 <think> 通道的思考增量进时间线（与工具调用交替的关键）
      if (thinking.length > prevThink.length) {
        appendTimelineThinking(ids.assistantId, thinking.slice(prevThink.length), sid)
        prevThink = thinking
      }
      const steps: { id: string; text: string }[] = []
      if (thinking) steps.push({ id: `${ids.assistantId}-think`, text: thinking })
      if (nativeThinking) steps.push({ id: `${ids.assistantId}-native`, text: nativeThinking })
      updateMessage(ids.assistantId, { content, thinking: steps }, sid)
    }
    // 轮次小计按轮 upsert（同一轮只保留最新一条，流式重放不堆积）
    const appendRoundStat = (assistantId: string, stat: NonNullable<Message['roundStats']>[number]) => {
      const msg = useChatStore.getState().messagesBySession[sid]
        ?.find((m) => m.id === assistantId)
        ?? (sid === useChatStore.getState().sessionId
          ? useChatStore.getState().messages.find((m) => m.id === assistantId)
          : undefined)
      const existing = msg?.roundStats ?? []
      const idx = existing.findIndex((s) => s.round === stat.round)
      const next = idx >= 0
        ? existing.map((s, i) => (i === idx ? stat : s))
        : [...existing, stat]
      return next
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
            round: typeof payload.round === 'number' ? payload.round : undefined,
          }, sid)
          // 时间线按时序记录工具段（与思考/技能交替渲染的关键）
          if (ids.assistantId) {
            appendTimelineSegment(ids.assistantId, {
              kind: 'tool',
              id: toolId,
              name: payload.name ?? 'unknown',
            }, sid)
          }
          // 技能加载在气泡上显性展示：模型自主调 loadSkill 时解析参数里的技能名
          if (payload.name === 'loadSkill' && payload.input) {
            try {
              const args = JSON.parse(payload.input) as { name?: string }
              if (args.name) mergeSkillsLoaded(ids.assistantId, [args.name], sid)
            } catch {
              // input 非 JSON 时忽略，工具细节仍在工具调用轨迹里可见
            }
          }
          break
        }
        case 'tool_result':
          if (payload.id) {
            updateToolCall(ids.assistantId, payload.id, {
              output: payload.output,
              status: 'completed',
              durationMs: typeof payload.durationMs === 'number' ? payload.durationMs : undefined,
            }, sid)
          }
          break
        case 'thinking':
          // 原生思考流（推理模型 reasoning 通道）：累积后与 <think> 内联拆分并列展示；
          // 增量同步喂给时间线（思考与工具交替）
          if (payload.content) {
            nativeThinking += payload.content
            if (ids.assistantId) appendTimelineThinking(ids.assistantId, payload.content, sid)
            applySplit(false)
          }
          break
        case 'round_stat':
          // 一轮 LLM 调用完成的小计（耗时/token），随消息持久化供气泡展示
          if (typeof payload.round === 'number') {
            updateMessage(ids.assistantId, { roundStats: appendRoundStat(ids.assistantId, {
              round: payload.round,
              inputTokens: typeof payload.inputTokens === 'number' ? payload.inputTokens : undefined,
              outputTokens: typeof payload.outputTokens === 'number' ? payload.outputTokens : undefined,
              durationMs: typeof payload.durationMs === 'number' ? payload.durationMs : undefined,
            }) }, sid)
          }
          break
        case 'progress':
          // 搜索/抓取/轮数预算进度（-1 = 该预算不在本链路生效，不展示对应进度）
          {
            const su = payload.searchUsed ?? -1
            const fu = payload.fetchUsed ?? -1
            const ru = payload.roundsUsed ?? -1
            if (su >= 0 || fu >= 0 || ru >= 0) {
              updateMessage(ids.assistantId, { progress: {
                searchUsed: su,
                searchMax: payload.searchMax ?? -1,
                fetchUsed: fu,
                fetchMax: payload.fetchMax ?? -1,
                roundsUsed: ru,
                roundsMax: payload.roundsMax ?? -1,
              } }, sid)
            }
          }
          break
        case 'skill': {
          // 用户指定技能：服务端已强制注入全文，前端在助手气泡上展示技能卡
          const names = Array.isArray(payload.names)
            ? payload.names.filter((n): n is string => typeof n === 'string')
            : []
          if (ids.assistantId && names.length) {
            mergeSkillsLoaded(ids.assistantId, names, sid)
            // 时间线记录技能段（skill 事件在流首到达，位于所有思考/工具之前）
            names.forEach((name, i) => {
              appendTimelineSegment(ids.assistantId, {
                kind: 'skill',
                id: `${ids.assistantId}-skill-${i}-${name}`,
                name,
              }, sid)
            })
          }
          break
        }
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
        case 'round':
          // agent 循环进入第 N 轮 LLM 调用（每轮"思考→工具"算一轮）：实时写入，气泡展示"第 N 轮"
          if (typeof payload.round === 'number' && payload.round > 0) {
            updateMessage(ids.assistantId, { agentRounds: payload.round }, sid)
            // 注入时机透明：插话发出时记了所在轮，模型看到该轮（round ≥ 发出轮）即标记已注入
            consumeInterjection(sid, payload.round)
          }
          break
        case 'usage': {
          const usagePatch: Partial<Message> = { usage: {
            model: payload.model ?? 'default',
            inputTokens: payload.inputTokens,
            outputTokens: payload.outputTokens,
            cachedTokens: payload.cachedTokens,
            contextWindow: payload.contextWindow,
            contextTokens: payload.contextTokens,
            durationMs: typeof payload.durationMs === 'number' ? payload.durationMs : undefined,
          } }
          // 权威终值：仅在有值时覆盖，避免把 round 事件写入的实时轮数抹成 undefined
          if (typeof payload.rounds === 'number' && payload.rounds > 0) {
            usagePatch.agentRounds = payload.rounds
          }
          updateMessage(ids.assistantId, usagePatch, sid)
          break
        }
        case 'done':
          applySplit(true)
          updateMessage(ids.assistantId, { isStreaming: false }, sid)
          break
        case 'notice':
          if (payload.type === 'watching') {
            watching = true
            onWatching?.(payload)
          } else if (payload.type === 'compacting' || payload.type === 'compacted'
              || payload.type === 'compaction_failed' || payload.type === 'degraded'
              || payload.type === 'budget_half' || payload.type === 'budget_low') {
            // 上下文整理进度（压缩/占位降级）与轮数预算水位：顶栏提示（不落消息体）
            setCompaction(sid, {
              type: payload.type,
              messageCount: payload.messageCount,
              estTokens: payload.estTokens,
              keptCount: payload.keptCount,
              estTokensAfter: payload.estTokensAfter,
              checkpointSeq: payload.checkpointSeq,
              round: payload.round,
              roundsMax: payload.roundsMax,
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
        case 'interjection_undelivered': {
          // 插话未送达（最终作答轮注入，没有下一轮、模型从未看到）：气泡标「未送达」，
          // 再交 InputArea 补发通道把文本转正式消息自动重发（延 800ms 等本条流 busy 落定）
          const texts = Array.isArray(payload.texts)
            ? payload.texts.filter((t): t is string => typeof t === 'string' && t.length > 0)
            : []
          if (texts.length) {
            useChatStore.getState().markInterjectionsUndelivered(sid, texts)
            setTimeout(() => {
              window.dispatchEvent(new CustomEvent('interjection-undelivered', { detail: { sessionId: sid, texts } }))
            }, 800)
          }
          break
        }
        case 'error':
          errored = true
          updateMessage(ids.assistantId, {
            isStreaming: false,
            error: payload.message ?? '未知错误',
            errorCode: payload.code ?? 'INTERNAL',
            errorDetail: payload.detail,
          }, sid)
          // 长任务自动续跑（PLAN-LONG-TASK + PLAN-CONTEXT-ANCHOR L4）：预算耗尽且开关开启时
          // 自动补发「继续当前任务：<resumeGoal>」，记忆里进度全在（超限检查在循环顶部），
          // 等效分段执行。段数上限 20，防跑飞；延迟 800ms 等本条流的 busy 状态落定，
          // 走 InputArea 的 auto-resume 事件通道（带段号与目标，区别于手动「继续」）。
          // UPSTREAM_TRANSIENT（超时/断连等瞬态故障）同链路：进度已落记忆，不该弹死错误卡
          if ((payload.code === 'BUDGET_EXHAUSTED' || payload.code === 'UPSTREAM_TRANSIENT')
              && payload.autoResume) {
            const seg = useChatStore.getState().bumpAutoResume(sid)
            // 分段上限 20（×单段预算 200 轮=4000 轮，实质不设限仍留兜底）；防跑飞靠
            // GuardedSearchTool/WebFetchTools 的会话级硬约束兜底
            if (seg <= 20) {
              const goal = typeof payload.resumeGoal === 'string' ? payload.resumeGoal : undefined
              // 评审 A1：按段数指数退避（1s/2s/4s…封顶 30s）——上游持续 5xx 时固定 800ms
              // 会在数秒内连发 20 段失败风暴；评审 A2：事件带 sid，续跑必须落回原会话
              // （长任务正是用户切走会话的高发场景，无 sid 会错投进当前浏览的会话）
              if (!goal) return // 无目标锚定（startTurnQuietly 失败）：只提示手动继续，不自动裸续
              const delayMs = Math.min(30_000, 1000 * 2 ** (seg - 1))
              setTimeout(() => {
                window.dispatchEvent(new CustomEvent('auto-resume', { detail: { seg, goal, sid } }))
              }, delayMs)
            }
          }
          // 会话忙（停止后的余热收尾 / 媒体生成占锁 / 跨窗口并发）：一律自动排队等收尾
          // 后重发，不再弹「请稍候再发送」的手动重试卡（2026-12-06 用户反馈：继续要立马响应）
          if (payload.code === 'SESSION_BUSY') {
            onBusyStopped?.()
          }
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
      updateMessage(ids.assistantId, { isStreaming: false }, sid)
      const cancelled = isAborted?.() ?? false
      if (!watching && cancelled) {
        // 用户叫停：占位气泡无条件撤掉——不管底层产出多少（停止的余热产出不归本次气泡），
        // 也不落「回复为空」噪音（2026-12-06 用户反馈：停止不该显示为空回复）
        dropMessage(ids.assistantId, sid)
      } else if (!watching && !raw.trim() && !errored && !hasMedia && !hasScene) {
        // 空回复兜底：模型没有产出任何文本（且无媒体附件/错误块）时显示占位文案；
        // 观看模式不显示占位（真正的内容属于被观看的那条消息）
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
            ...(localStorage.getItem('himate.auth.token')
              ? { Authorization: `Bearer ${localStorage.getItem('himate.auth.token')}` }
              : {}),
          },
          body: JSON.stringify({ sessionId: targetSessionId }),
          signal: controller.signal,
        })
        if (!resp.ok || !resp.body) {
          if (resp.status === 401) {
            localStorage.removeItem('himate.auth.token')
            window.dispatchEvent(new CustomEvent('himate:unauthorized'))
          }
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
        }, () => controller.signal.aborted)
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

  /** 停止后的余热锁排队（SESSION_BUSY + blockedByStopped）：撤错误占位气泡，轮询后台
   *  收尾（带 stopped 的余热条目消失即收尾完，上限 90s），完成后自动重发本条消息。
   *  同会话已有排队在等时**合并消息文本**（排队中的 req 上追加，附件字段以新消息为准）——
   *  收尾完成后一次发出，先排的消息不蒸发。
   *  三条退出路径保证绝不双发：新一轮排队取代（令牌不符）/ 用户手动发送（abortRefs 命中）/
   *  等待期间再次叫停（dismissedStreams 晚于进队时刻）。 */
  const queueRetryAfterStop = (sid: string, req: ChatRequest, assistantId: string) => {
    dropMessage(assistantId, sid)
    // 已有排队在等：合并文本进既有待发请求（保留原令牌与轮询循环，不重启）
    const pending = pendingRetryReqs.current.get(sid)
    if (pending && busyRetryTokens.current.has(sid)) {
      const mergedMessage = [pending.message, req.message].filter((t) => t && t.trim()).join('\n\n')
      pendingRetryReqs.current.set(sid, { ...req, message: mergedMessage })
      return
    }
    pendingRetryReqs.current.set(sid, req)
    const enqueuedAt = Date.now()
    const token = Date.now()
    busyRetryTokens.current.set(sid, token)
    void (async () => {
      let timedOut = true
      for (let i = 0; i < 90; i++) {
        await new Promise((r) => setTimeout(r, 1000))
        if (busyRetryTokens.current.get(sid) !== token) return
        const dismissedAt = useChatStore.getState().dismissedStreams[sid]
        if (dismissedAt !== undefined && dismissedAt > enqueuedAt) {
          busyRetryTokens.current.delete(sid)
          pendingRetryReqs.current.delete(sid)
          useChatStore.getState().addMessage({
            id: uid(),
            role: 'assistant',
            type: 'text',
            content: '',
            isStreaming: false,
            error: '该消息已因停止操作取消，不再排队发送。如仍需要请重新发送。',
            errorCode: 'SESSION_BUSY',
          }, sid)
          return
        }
        if (abortRefs.current.has(sid)) {
          pendingRetryReqs.current.delete(sid)
          return
        }
        const active = await fetchActiveStreams(true)
        if (!active.some((a) => a.sessionId === sid)) {
          timedOut = false
          break
        }
      }
      if (busyRetryTokens.current.get(sid) !== token) return
      busyRetryTokens.current.delete(sid)
      const mergedReq = pendingRetryReqs.current.get(sid) ?? req
      pendingRetryReqs.current.delete(sid)
      if (timedOut) {
        useChatStore.getState().addMessage({
          id: uid(),
          role: 'assistant',
          type: 'text',
          content: '',
          isStreaming: false,
          error: '上一条回复后台收尾超时，自动重试已停止，请重新发送。',
          errorCode: 'SESSION_BUSY',
        }, sid)
        return
      }
      if (abortRefs.current.has(sid)) return
      void streamChatRef.current?.(mergedReq, sid)
    })()
  }

  const streamChat = useCallback(
    async (req: ChatRequest, targetSid?: string) => {
      // 发起时刻的会话固化：排队重发时仍归属原会话，不受用户切走影响
      const sid = targetSid ?? useChatStore.getState().sessionId
      // steer 模式：该会话已有流在进行时打断它，新消息立即接管（而非忽略本次提交）；
      // 服务端同步脱离订阅。新请求若撞上未释放的会话锁会回落观看模式，等旧流结束后自动重发
      const existing = abortRefs.current.get(sid)
      if (existing) {
        existing.abort()
        void cancelSessionStream(sid)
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
      setProcessing(true, sid)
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
            ...(localStorage.getItem('himate.auth.token')
              ? { Authorization: `Bearer ${localStorage.getItem('himate.auth.token')}` }
              : {}),
          },
          body: JSON.stringify({ ...req, sessionId: sid, clientAssistantId: assistantId }),
          signal: controller.signal,
        })

        if (!resp.ok || !resp.body) {
          if (resp.status === 401) {
            localStorage.removeItem('himate.auth.token')
            window.dispatchEvent(new CustomEvent('himate:unauthorized'))
          }
          throw new Error(`SSE 连接失败: ${resp.status}`)
        }

        watching = await consumeSSE(resp, sid, { assistantId }, undefined, () => controller.signal.aborted,
          () => queueRetryAfterStop(sid, req, assistantId))
        // 观看模式结束：本次消息没有真正发出（服务端仍在跑别的流），先退掉本地占位气泡，
        // 等当前流真正结束后再重发（有限排队）。绝不立即递归重发——否则会在流未结束时反复重连。
        if (watching) {
          const retryKey = `${sid}:${assistantId}`
          const retried = watchRetries.current.get(retryKey) ?? 0
          if (retried >= 3) {
            watchRetries.current.delete(retryKey)
            useChatStore.getState().setSessionQueued(sid, false)
            // 占位气泡已在首次进队时被 dropMessage 删除，updateMessage 会空转——
            // 改用独立错误气泡补反馈（与下方取消提示气泡同款）
            useChatStore.getState().addMessage({
              id: uid(),
              role: 'assistant',
              type: 'text',
              content: '',
              isStreaming: false,
              error: '该会话仍在生成，本条消息未能排队发送，请稍候再试。',
              errorCode: 'SESSION_BUSY',
            }, sid)
            return
          }
          // 占位气泡退掉：本次没有真正发出，真正的内容属于被观看的那条消息。
          // 排队等待改用列表尾部的稳定「排队 loading」提示条（queuedSessions），
          // 不再反复增删气泡——那正是停止后发「继续」页面抖动几次的来源
          dropMessage(assistantId, sid)
          useChatStore.getState().setSessionQueued(sid, true)
          watchRetries.current.set(retryKey, retried + 1)
          // 轮询服务端活跃流，等它结束后再重发；最多等 90 秒，超时也重发（由服务端再判定）。
          // 等待期间用户点了停止（dismissedStreams 有**晚于进队时刻**的记录）→ 放弃重发（旧口径
          // 无条件重发会把用户已叫停的消息重新发出去）；同会话又起了新流（本窗口 abortRefs 命中）→
          // 顺延等待，避免双排队互踩。叫停记录按时间戳比较而非存在性：历史叫停（早于进队）
          // 不属于本次消息，存在性判断会把 24 小时内的任何后续排队误杀成「已取消」
          const enqueuedAt = Date.now()
          const stoppedDuringWait = () => {
            const dismissedAt = useChatStore.getState().dismissedStreams[sid]
            return dismissedAt !== undefined && dismissedAt > enqueuedAt
          }
          void (async () => {
            for (let i = 0; i < 90; i++) {
              await new Promise((r) => setTimeout(r, 1000))
              if (stoppedDuringWait()) {
                // 占位气泡已在进队时退掉：补一条独立的取消提示气泡
                useChatStore.getState().setSessionQueued(sid, false)
                useChatStore.getState().addMessage({
                  id: uid(),
                  role: 'assistant',
                  type: 'text',
                  content: '',
                  isStreaming: false,
                  error: '该消息已因停止操作取消，不再排队发送。如仍需要请重新发送。',
                  errorCode: 'SESSION_BUSY',
                }, sid)
                watchRetries.current.delete(retryKey)
                return
              }
              if (abortRefs.current.has(sid)) continue
              const active = await fetchActiveStreams()
              if (!active.some((a) => a.sessionId === sid)) break
            }
            if (stoppedDuringWait()) {
              watchRetries.current.delete(retryKey)
              useChatStore.getState().setSessionQueued(sid, false)
              return
            }
            // 退出排队：占位气泡由重发的 streamChat 自己补（此时旧流已结束，请求会被真正受理）
            useChatStore.getState().setSessionQueued(sid, false)
            void streamChatRef.current?.(req, sid)
          })()
          return
        }
        watchRetries.current.delete(`${sid}:${assistantId}`)
      } catch (err) {
        if (err instanceof DOMException && err.name === 'AbortError') {
          // 用户主动取消：保留已生成的部分内容；产出为空（无文本/工具轨迹）时撤除气泡。
          // 评审 A3：abort 立即 reject，主路径走的是这里——62de866 的兜底块基本不可达，
          // 产出前点停止若只关流式标记，MessageItem 会把空气泡渲染成「(回复为空)」
          const st = useChatStore.getState()
          const src = sid === st.sessionId ? st.messages : (st.messagesBySession[sid] ?? [])
          const bubble = src.find((m) => m.id === assistantId)
          const hasOutput = !!bubble && (!!bubble.content?.trim() || (bubble.toolCalls?.length ?? 0) > 0)
          if (hasOutput) {
            updateMessage(assistantId, { isStreaming: false }, sid)
          } else {
            dropMessage(assistantId, sid)
          }
        } else {
          updateMessage(assistantId, {
            isStreaming: false,
            error: err instanceof Error ? err.message : String(err),
            errorCode: 'INTERNAL',
          }, sid)
        }
      } finally {
        // busy 计数收尾总是执行（计数制，重复减安全）：停止/steer 打断后旧流也要减计数，
        // 否则 busySessions 永久残留、会话卡在「生成中」
        setProcessing(false, sid)
        // 所有权校验：仅当本流仍是该会话的当前流时才清复位会话级标记，
        // 防止被 steer 打断的旧流在异步 catch 后把新流的处理状态误关
        if (abortRefs.current.get(sid) === controller) {
          abortRefs.current.delete(sid)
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
      addToolCall,
      updateToolCall,
      mergeSkillsLoaded,
      dropMessage,
      setProcessing,
      setSessionStreaming,
    ],
  )

  streamChatRef.current = streamChat
  return { streamChat, watchSession, abort }
}
