import { useCallback, useRef } from 'react'
import { flushMessagePushes, useChatStore, uid } from '../stores/chatStore'
import { cancelSessionStream, getClientId } from '../api/client'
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
    addSessionConfirm,
    dropMessage,
    consumeInterjection,
  } = useChatStore()

  // 每会话独立的 AbortController（切走会话不影响后台流，可按会话取消）
  const abortRefs = useRef<Map<string, AbortController>>(new Map())
  // 静默重发次数（真停止语义）：按会话计数——重发走 streamChat 每次生成新 assistantId，
  // 按消息键控计数永不达上限（评审 P0-1）；上限 5 次防打转，超限补错误气泡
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
    /** 主流标记：streamChat 传 true——流结束感知 abort（done/abort 竞态窗）时标 stopped 保留
     *  气泡；观看流（watchSession）不传，维持原行为（关窗撤除本地影子气泡） */
    markStoppedOnCancel?: boolean,
  ): Promise<boolean> => {
    if (!resp.body) return false
    const reader = resp.body.getReader()
    const decoder = new TextDecoder('utf-8')
    let buffer = ''
    // 观看模式标记：notice(watching) 事件置位
    let watching = false
    // 累积的原始文本（含 think 标签），每次事件全量重拆出思考与正文
    let raw = ''
    // 已归入时间线旁白段的正文游标（字符数）。工具调用到达时把 [游标, 正文末尾)
    // 切成一个 text 段——这段正文正是模型在两次工具之间的解说词，天然按工具边界分块。
    // 最终回答留在正文气泡（没有后续 tool_call 触发切分），不进时间线。
    let narrationCursor = 0
    // 原生思考流（thinking SSE 事件，推理模型 reasoning 通道）：与 <think> 内联拆分并列展示
    let nativeThinking = ''
    // 已喂给时间线的 <think> 内联思考文本（splitThink 前缀稳定，长度差即本次增量）
    let prevThink = ''
    // 空回复兜底的排除条件：出过错或产出过媒体附件时不算"回复为空"
    let errored = false
    let hasMedia = false
    let hasScene = false
    /** 把工具调用前累积的正文切成旁白段插进时间线（最终回答不调用，留在正文气泡）。 */
    const flushNarration = () => {
      if (!ids.assistantId) return
      const { content } = splitThink(raw, false)
      const delta = content.slice(narrationCursor).trim()
      narrationCursor = content.length
      if (!delta) return
      appendTimelineSegment(ids.assistantId, {
        kind: 'text',
        id: `${ids.assistantId}-narr-${narrationCursor}`,
        text: delta,
      }, sid)
    }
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
          // 工具调用前先落旁白段：模型在两次工具之间说的话按这个边界天然分块，
          // 时间线上就呈现「解说 → 工具 → 解说 → 工具」的真实时序（截图口径）
          flushNarration()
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
        case 'interjected': {
          // 插话上屏广播（KNOWN-ISSUE-INTERJECT-TAIL-RACE）：interject 受理成功即经 hub
          // 发到所有订阅端——观看端同步上屏插话气泡（不再画面分叉），插话端本地已上过则幂等跳过
          const round = typeof payload.round === 'number' ? payload.round : 0
          const text = typeof payload.text === 'string' ? payload.text : ''
          if (text) {
            useChatStore.getState().addInterjectedMessage(sid, text, round)
          }
          break
        }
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
          // 收尾期降级排队（2026-12-15）：done 已发出即本端回合结束，立即清本地 busy 计数
          // ——后端 detach 与登记表出表放锁之间有窗口，3s 轮询的 activeStreams 可能还带
          // 该会话条目（closing 标记未及刷新）；不清计数 ownerBusy 在收尾窗口内仍为真，
          // 新发送会走插话被后端拒绝成黑洞。计数制幂等，streamChat finally 重复清安全
          useChatStore.getState().setProcessing(false, sid)
          // 插话挂起自愈（KNOWN-ISSUE-INTERJECT-TAIL-RACE 兜底）：流收尾后 5s 内既无
          // consumed（round 事件）也无 undelivered（收尾事件丢失/迟到插话被闸门拒绝后
          // 前端没走补发链路），挂起的「已插话」气泡转「未送达」并自动补发
          setTimeout(() => {
            useChatStore.getState().markInterjectionsStuck(sid)
          }, 5000)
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
              incrementTokens: payload.incrementTokens,
              contextWindow: payload.contextWindow,
              gateTokens: payload.gateTokens,
              reason: payload.reason,
              round: payload.round,
              roundsMax: payload.roundsMax,
            })
          }
          break
        case 'confirm_required':
          // 危险操作确认：入会话队列（输入框上方浮卡的唯一数据源），并挂到该会话
          // 正在运行的最新工具调用上（工具行「等待确认」徽标）。SSE 是即时通道，
          // 断线/晚接入由 ConfirmPanel 的服务端对账轮询兑底
          if (payload.confirmId) {
            addSessionConfirm(sid, {
              confirmId: payload.confirmId,
              description: payload.description ?? '',
              kind: payload.kind ?? 'shell',
            })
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
          // 等效分段执行。UPSTREAM_TRANSIENT（超时/断连等瞬态故障）同链路，但上限压到 3 段：
          // 提供方抖动值得试几次，提供方真挂掉时续 20 段只是烧钱刷历史（2026-12-12 续跑风暴）。
          // 只有「拥有这条流的窗口」才续跑：观看端/旁观端也收得到同一个 error 广播，若各自
          // 重发就变成 N 份并发续跑。watching 由 notice(watching) 置位，是本地最可靠的归属判据。
          // CONTEXT_OVERFLOW（上下文超窗口）：后端已置强制压缩信号，续跑请求进来时先折叠
          // 再发模型——即「压缩一次 + 重试一次」
          const resumeCap = payload.code === 'UPSTREAM_TRANSIENT' ? 3 : 20
          if (!watching
              && (payload.code === 'BUDGET_EXHAUSTED' || payload.code === 'UPSTREAM_TRANSIENT'
              || payload.code === 'CONTEXT_OVERFLOW')
              && payload.autoResume) {
            const seg = useChatStore.getState().bumpAutoResume(sid)
            // 分段上限（计数持久化，刷新页面不清零）：预算耗尽 20 段（×单段预算 200 轮=
            // 4000 轮，实质不设限仍留兜底）；瞬态失败 3 段。超限不再续跑，留错误卡给用户手动重试
            if (seg <= resumeCap) {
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
        if (markStoppedOnCancel) {
          // 用户叫停（done/abort 竞态窗：done 先到而停止信号也已置位）：保留气泡标 stopped，
          // 已发生的思考/工具时间线不蒸发（与 streamChat catch 的 AbortError 分支同语义）
          updateMessage(ids.assistantId, { stopped: true }, sid)
        } else {
          // 观看流关闭：撤掉本地影子气泡（原行为；真实气泡由发起窗口权威推送）
          dropMessage(ids.assistantId, sid)
        }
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
            'X-Client-Id': getClientId(),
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
          // 纯附件场景正文为空但有 userFiles，也要渲染附件气泡（条件不能卡正文非空）
          if (payload.userMessageId && (payload.userMessage || payload.userFiles?.length)) {
            // 附件清单随 watching 事件同步（2026-12-12）：观看端重建与发起端同构的附件气泡
            // （图片内联预览 + 文档卡），url 按 image kind 拼 /files/ 访问地址
            const watchFiles = payload.userFiles?.length
              ? payload.userFiles.map((f) => ({
                  ...f,
                  url: f.kind === 'image' ? `/files/${f.path}` : undefined,
                }))
              : undefined
            addMessage({
              id: payload.userMessageId,
              role: 'user',
              content: payload.userMessage,
              type: watchFiles?.length
                ? (watchFiles.some((f) => f.kind === 'image') ? 'image' : 'file')
                : 'text',
              files: watchFiles,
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
          // 幂等补位：addMessage 对已存在的同 id 消息（本地历史/另一窗口推送过的已完结
          // 气泡）直接跳过，isStreaming:true 传不进去——观看端复活不了流式态，turn-process
          // 头部停在「已处理」而发起端在跑（2026-12-10 实测画面分叉第二根因）。显式拉回
          // 流式态；正文/轨迹由后续快照重放与实时事件填充
          updateMessage(ids.assistantId, { isStreaming: true }, targetSessionId)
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

  /**
   * 静默重发（真停止语义）：停止后旧流秒级死亡（工具边界自杀 / LLM 尾流流完），撞锁
   * 只需短暂等待后原样重发——无横幅、无排队态、无消息合并，占位气泡由重发的
   * streamChat 重建。按会话计数上限 5 次防打转（重发走 streamChat 每次生成新
   * assistantId，按消息键控计数永不达上限——评审 P0-1）；等待期间用户再发新消息
   * （abortRefs 命中）→ 旧消息作废安静放弃，绝不顶替新流；再次叫停（dismissedStreams
   * 晚于本次进队时刻）→ 放弃重发并补取消提示气泡。setTimeout 即忘，无令牌/合并机器。
   */
  const silentRetryAfterStop = (sid: string, req: ChatRequest) => {
    const retried = watchRetries.current.get(sid) ?? 0
    if (retried >= 5) {
      watchRetries.current.delete(sid)
      useChatStore.getState().addMessage({
        id: uid(),
        role: 'assistant',
        type: 'text',
        content: '',
        isStreaming: false,
        error: '该会话仍在处理上一条回复，本条消息未能发出，请稍候重试。',
        errorCode: 'SESSION_BUSY',
      }, sid)
      return
    }
    watchRetries.current.set(sid, retried + 1)
    const enqueuedAt = Date.now()
    // 指数退避：800ms 起步保「立马响应」（2026-12-06 用户反馈），封顶 12.8s——后端看门狗
    // 承诺 15s 归还锁，前 3 次重试（~5.6s 内）覆盖常规窗口；后端真被拖死（如压缩卡死）
    // 时不再 1.5s 一次硬轮询刷出请求风暴（2026-12-08 事故：81s 内上百条 chatStream）
    const delayMs = Math.min(800 * 2 ** (retried - 1), 12_800)
    setTimeout(() => {
      const st = useChatStore.getState()
      // 窗口内用户已发新消息：旧消息作废，安静放弃——此时重发会在 streamChat 开头
      // abort 掉新流，把用户刚发的内容连同服务端回合一起杀掉（评审 P0-1）
      if (abortRefs.current.has(sid)) {
        watchRetries.current.delete(sid)
        return
      }
      const dismissedAt = st.dismissedStreams[sid]
      if (dismissedAt !== undefined && dismissedAt > enqueuedAt) {
        // 等待期间用户再次叫停：放弃重发，补一条独立的取消提示气泡
        watchRetries.current.delete(sid)
        st.addMessage({
          id: uid(),
          role: 'assistant',
          type: 'text',
          content: '',
          isStreaming: false,
          error: '该消息已因停止操作取消，不再发送。如仍需要请重新发送。',
          errorCode: 'SESSION_BUSY',
        }, sid)
        return
      }
      void streamChatRef.current?.(req, sid)
    }, delayMs)
  }

  const streamChat = useCallback(
    async (req: ChatRequest, targetSid?: string) => {
      // 发起时刻的会话固化：排队重发时仍归属原会话，不受用户切走影响
      const sid = targetSid ?? useChatStore.getState().sessionId
      // 观看端输入锁（PLAN-MULTI-CLIENT-SESSION R2/R3）：非 owner 的跨浏览器观看端
      // 不打断别人的流，消息入可靠发件箱（≤5 条），流收尾后由轮询自动串行发出。
      // 判定只看 ownerId（R6.3）：自己（或复制标签页继承了 clientId 的 owner 分身）直发；
      // 其余一律排队——早期版本用 !abortRefs.has(sid) 排除本端流，但观看端 auto-join 的
      // watch 控制器同样占着 abortRefs，会把观看看成 owner 直发（steer 分支还会
      // cancelSessionStream 误杀发起端的流）
      const active = useChatStore
        .getState()
        .activeStreams.find((s) => s.sessionId === sid)
      if (active && active.ownerId && active.ownerId !== getClientId()) {
        useChatStore.getState().enqueueOutbox(sid, req)
        // 排队气泡：发送流程的乐观气泡（send 已上屏）就地转「排队中」，不再追加第二条；
        // 无乐观气泡的调用方（auto-resume 等）补一条。id 复用 clientUserMessageId 保证去重
        const queuedId = req.clientUserMessageId ?? uid()
        const st = useChatStore.getState()
        const inCurrent = sid === st.sessionId
        const exists = (inCurrent ? st.messages : (st.messagesBySession[sid] ?? []))
          .some((m) => m.id === queuedId)
        if (exists) {
          updateMessage(queuedId, { queued: true }, sid)
        } else {
          addMessage(
            {
              id: queuedId,
              role: 'user',
              type: 'text',
              content: req.message ?? '',
              isStreaming: false,
              queued: true,
            },
            sid,
          )
        }
        return
      }
      // steer 模式：该会话已有流在进行时打断它，新消息立即接管（而非忽略本次提交）；
      // 服务端同步脱离订阅。新请求若撞上未释放的会话锁会回落观看模式，等旧流结束后自动重发
      const existing = abortRefs.current.get(sid)
      if (existing) {
        existing.abort()
        void cancelSessionStream(sid)
      }
      // assistant 消息 id 生成后随请求上报（供观看端复用）；type 必须带：气泡渲染分支按 type 判定，
      // 缺 type 时气泡壳渲染但内容分支全跳过——出现「空白气泡」（2026-12-11）
      const assistantId = uid()
      addMessage({
        id: assistantId,
        role: 'assistant',
        type: 'text',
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
            'X-Client-Id': getClientId(),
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
          () => {
            // busy 路径（评审 P0-1）：占位气泡已被 error 事件污染，重发前撤掉——
            // 否则每次碰撞残留一条错误气泡，无限重试时堆积
            dropMessage(assistantId, sid)
            silentRetryAfterStop(sid, req)
          }, true)
        if (watching) {
          // 观看模式：本次消息没有真正发出（服务端锁被上一条流占用）。真停止语义下旧流
          // 秒级死亡（工具边界自杀 / token 尾流流完），撤掉占位气泡后静默重发即可——
          // 无横幅、无排队态、无 90 秒轮询。占位气泡由重发的 streamChat 重建。
          // 「观看」本身已消费了旧流的尾流事件（含 done），结束即代表旧流收尾推进过；
          // 若重发仍撞锁（尾流未死透），会再次进入观看/SESSION_BUSY 路径，计数器兜底。
          dropMessage(assistantId, sid)
          silentRetryAfterStop(sid, req)
          return
        }
        // 真正受理（非观看）：清本会话的重试计数
        watchRetries.current.delete(sid)
      } catch (err) {
        if (err instanceof DOMException && err.name === 'AbortError') {
          // 用户主动取消（真停止语义）：气泡无条件保留并标 stopped——已发生的思考/工具调用
          // 是真实过程，不该因撤除凭空蒸发；此前 hasOutput 判断存在竞态（abort 时刻最后的
          // toolCall SSE 帧可能未消费，本地误判无产出而撤气泡）。 TurnProcess 头部据 stopped
          // 显示「已停止」，正文为空时不渲染「(回复为空)」占位
          updateMessage(assistantId, { isStreaming: false, stopped: true }, sid)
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
